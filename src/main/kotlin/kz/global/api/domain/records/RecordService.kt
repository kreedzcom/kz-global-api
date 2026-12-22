package kz.global.api.domain.records

import kz.global.api.auth.lockActiveGameServer
import kz.global.api.config.SecurityConfig
import kz.global.api.db.tables.*
import kz.global.api.domain.players.PlayerBanService
import kz.global.api.events.AuditLogger
import kz.global.api.events.KzEvent
import kz.global.api.events.KzEventBus
import kz.global.api.metrics.KzMetrics
import kz.global.api.metrics.RecordRejectReason
import kz.global.api.util.uuidV7
import kz.global.api.ws.AddRecordPayload
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.micrometer.core.instrument.Timer
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import java.sql.SQLException
import kotlin.time.Clock
import kotlin.uuid.Uuid

sealed class RecordResult {
    data object ServerInactive : RecordResult()
    data class Accepted(val recordId: Uuid, val isPb: Boolean) : RecordResult()
    data class Duplicate(val recordId: Uuid) : RecordResult()
    data class Rejected(val reason: String) : RecordResult()
}

private sealed class FlagOutcome {
    data object Missing : FlagOutcome()
    data object AlreadyFlagged : FlagOutcome()
    data class Flagged(val recordId: Uuid, val serverId: Int, val localUid: String) : FlagOutcome()
}

private data class LeaderboardResult(
    val recordId: Uuid,
    val isPb: Boolean,
    val isGlobalBestNub: Boolean,
    val isGlobalBestPro: Boolean,
)

class RecordService(
    private val eventBus: KzEventBus,
    private val auditLogger: AuditLogger,
    private val metrics: KzMetrics,
    private val playerBanService: PlayerBanService,
    private val security: SecurityConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val log = LoggerFactory.getLogger(RecordService::class.java)

    suspend fun submit(
        serverId: Int,
        pluginVersionId: Int,
        payload: AddRecordPayload,
    ): RecordResult {
        withContext(ioDispatcher) {
            suspendTransaction { findDuplicate(serverId, payload) }
        }?.let { return it }

        if (playerBanService.isBanned(payload.steamid)) {
            metrics.recordRejected(RecordRejectReason.BANNED)
            return RecordResult.Rejected("Player is banned")
        }

        val globalBestRejection = checkGlobalBestTimeImprovementRatio(payload)
        if (globalBestRejection != null) {
            metrics.recordRejected(RecordRejectReason.GLOBAL_BEST_TIME_RATIO)
            return RecordResult.Rejected(globalBestRejection)
        }

        val txResult = persistRecord(serverId, pluginVersionId, payload)

        if (txResult is RecordResult.Accepted) {
            return txResult
        }
        if (txResult is RecordResult.Rejected) {
            metrics.recordRejected(RecordRejectReason.BELOW_MIN_TIME)
            return txResult
        }
        if (txResult is RecordResult.Duplicate) {
            metrics.recordRejected(RecordRejectReason.DUPLICATE)
            return txResult
        }
        return txResult as RecordResult
    }

    suspend fun finalizePendingLeaderboard(recordId: Uuid, stagedReplayKey: String, communityName: String? = null): Boolean = withContext(ioDispatcher) {
        val finalized = suspendTransaction {
            if (!lockActiveRecordServer(recordId)) return@suspendTransaction null
            if (!lockRecordMap(recordId)) return@suspendTransaction null
            val row = MapRecordsTable
                .selectAll()
                .where { MapRecordsTable.id eq recordId }
                .singleOrNull()
                ?: return@suspendTransaction null

            if (row[MapRecordsTable.flagged]) return@suspendTransaction null
            if (!row[MapRecordsTable.leaderboardPending]) return@suspendTransaction null
            if (row[MapRecordsTable.replayR2Key] != null) return@suspendTransaction null

            val localUid = row[MapRecordsTable.localUid]
            val steamid = row[MapRecordsTable.playerSteamid]
            val mapName = row[MapRecordsTable.mapName]
            val timeMs = row[MapRecordsTable.timeMs]
            val gochecks = row[MapRecordsTable.gochecks]
            val serverId = row[MapRecordsTable.serverId]
            val checkpoints = row[MapRecordsTable.checkpoints]

            val (isPb, isGlobalBestNub, isGlobalBestPro) = applyLeaderboardUpdates(steamid, mapName, recordId, timeMs, gochecks)

            MapRecordsTable.update({ MapRecordsTable.id eq recordId }) {
                it[leaderboardPending] = false
                it[replayR2Key] = stagedReplayKey
                it[MapRecordsTable.communityName] = communityName
            }

            if (isGlobalBestNub || isGlobalBestPro) metrics.globalBestTimes.increment()

            Triple(
                LeaderboardResult(recordId, isPb, isGlobalBestNub, isGlobalBestPro),
                AddRecordPayload(steamid, mapName, timeMs, localUid, checkpoints, gochecks),
                serverId,
            )
        } ?: return@withContext false

        emitEvents(finalized.first, finalized.second, finalized.third)
        true
    }

    suspend fun flagInvalidReplay(recordId: Uuid, reason: String, stagedReplayKey: String? = null): Boolean = withContext(ioDispatcher) {
        val outcome = suspendTransaction {
            if (stagedReplayKey != null && !lockActiveRecordServer(recordId)) return@suspendTransaction FlagOutcome.Missing
            if (!lockRecordMap(recordId)) return@suspendTransaction FlagOutcome.Missing
            val row = MapRecordsTable
                .selectAll()
                .where { MapRecordsTable.id eq recordId }
                .singleOrNull()
                ?: return@suspendTransaction FlagOutcome.Missing

            // Upload outcomes compete only while this record is awaiting its first replay.
            if (stagedReplayKey != null) {
                if (row[MapRecordsTable.replayR2Key] != null ||
                    (!row[MapRecordsTable.leaderboardPending] && !row[MapRecordsTable.flagged])
                ) return@suspendTransaction FlagOutcome.Missing

                MapRecordsTable.update({ MapRecordsTable.id eq recordId }) {
                    it[replayR2Key] = stagedReplayKey
                    // A staff flag may have arrived before the validation result.
                    if (row[MapRecordsTable.flagged]) {
                        it[flagReason] = reason
                        it[leaderboardPending] = false
                    }
                }
            }

            if (row[MapRecordsTable.flagged]) {
                return@suspendTransaction FlagOutcome.AlreadyFlagged
            }

            val localUid = row[MapRecordsTable.localUid]
            val wasPending = row[MapRecordsTable.leaderboardPending]
            val serverId = row[MapRecordsTable.serverId]

            MapRecordsTable.update({ MapRecordsTable.id eq recordId }) {
                it[flagged] = true
                it[flagReason] = reason
                it[leaderboardPending] = false
            }

            if (!wasPending) {
                LeaderboardRepairService().repairForRecord(
                    RecordSnapshot(
                        id = recordId,
                        playerSteamid = row[MapRecordsTable.playerSteamid],
                        mapName = row[MapRecordsTable.mapName],
                        timeMs = row[MapRecordsTable.timeMs],
                        gochecks = row[MapRecordsTable.gochecks],
                        localUid = localUid,
                        flagged = true,
                        replayR2Key = row[MapRecordsTable.replayR2Key],
                    ),
                    invalidated = true,
                )
            }
            FlagOutcome.Flagged(recordId, serverId, localUid)
        }

        when (outcome) {
            FlagOutcome.Missing -> false
            FlagOutcome.AlreadyFlagged -> true
            is FlagOutcome.Flagged -> {
                metrics.flaggedRecords.increment()
                auditLogger.log("RECORD_FLAGGED", outcome.serverId, buildJsonObject {
                    put("record_id", outcome.recordId.toString())
                    put("local_uid", outcome.localUid)
                    put("reason", reason)
                })
                true
            }
        }
    }

    private suspend fun checkGlobalBestTimeImprovementRatio(payload: AddRecordPayload): String? {
        val ratio = security.maxGlobalBestTimeImprovementRatio ?: return null
        if (ratio <= 0.0 || ratio >= 1.0) return null

        val category = if (payload.gochecks == 0) "pro" else "nub"
        val existingGlobalBestTime = withContext(ioDispatcher) {
            suspendTransaction {
                val globalBest = GlobalBestTimesTable
                    .selectAll()
                    .where {
                        (GlobalBestTimesTable.mapName eq payload.mapName) and
                            (GlobalBestTimesTable.category eq category)
                    }
                    .singleOrNull()
                    ?: return@suspendTransaction null

                MapRecordsTable
                    .selectAll()
                    .where { MapRecordsTable.id eq globalBest[GlobalBestTimesTable.recordId] }
                    .singleOrNull()
                    ?.get(MapRecordsTable.timeMs)
            }
        } ?: return null

        val minAllowed = (existingGlobalBestTime * (1.0 - ratio)).toLong()
        if (payload.timeMs < minAllowed) {
            return "Run exceeds the allowed improvement ratio for the global best time"
        }
        return null
    }

    private fun findDuplicate(serverId: Int, payload: AddRecordPayload): RecordResult? {
        val existing = MapRecordsTable
            .selectAll()
            .where { (MapRecordsTable.serverId eq serverId) and (MapRecordsTable.localUid eq payload.localUid) }
            .singleOrNull() ?: return null
        return if (
            existing[MapRecordsTable.playerSteamid] == payload.steamid &&
            existing[MapRecordsTable.mapName] == payload.mapName &&
            existing[MapRecordsTable.timeMs] == payload.timeMs &&
            existing[MapRecordsTable.checkpoints] == payload.checkpoints &&
            existing[MapRecordsTable.gochecks] == payload.gochecks
        ) {
            RecordResult.Duplicate(existing[MapRecordsTable.id])
        } else {
            RecordResult.Rejected("Record UID already belongs to a different submission")
        }
    }

    private suspend fun persistRecord(
        serverId: Int,
        pluginVersionId: Int,
        payload: AddRecordPayload,
    ): Any = withContext(ioDispatcher) {
        val sample = Timer.start()
        try {
            suspendTransaction {
                if (!lockActiveGameServer(serverId)) return@suspendTransaction RecordResult.ServerInactive
                findDuplicate(serverId, payload)?.let { return@suspendTransaction it }

                val minTime = MapMinimumTimesTable
                    .selectAll()
                    .where { MapMinimumTimesTable.mapName eq payload.mapName }
                    .singleOrNull()
                    ?.get(MapMinimumTimesTable.minTimeMs)

                if (minTime != null && payload.timeMs < minTime) {
                    log.warn("Rejected: {}ms below minimum {}ms for map {}", payload.timeMs, minTime, payload.mapName)
                    return@suspendTransaction RecordResult.Rejected("Time below map minimum")
                }

                MapsTable.insertIgnore { it[name] = payload.mapName }

                val now = Clock.System.now()
                PlayersTable.insertIgnore {
                    it[steamid] = payload.steamid
                    it[lastNickname] = payload.steamid
                    it[lastSeenAt] = now
                }

                val recordId = uuidV7()

                MapRecordsTable.insert {
                    it[id] = recordId
                    it[MapRecordsTable.serverId] = serverId
                    it[playerSteamid] = payload.steamid
                    it[mapName] = payload.mapName
                    it[timeMs] = payload.timeMs
                    it[checkpoints] = payload.checkpoints
                    it[gochecks] = payload.gochecks
                    it[localUid] = payload.localUid
                    it[MapRecordsTable.pluginVersionId] = pluginVersionId
                    it[leaderboardPending] = true
                }

                log.info(
                    "Accepted (leaderboard pending replay): {} record={} map={} time={}ms",
                    payload.steamid,
                    recordId,
                    payload.mapName,
                    payload.timeMs,
                )
                metrics.recordsSubmitted.increment()
                RecordResult.Accepted(recordId, isPb = false)
            }.also {
                sample.stop(metrics.recordPersistLatency)
            }
        } catch (e: Exception) {
            sample.stop(metrics.recordPersistLatency)
            if (!isUniqueConstraintViolation(e)) throw e
            suspendTransaction { findDuplicate(serverId, payload) } ?: throw e
        }
    }

    private fun applyLeaderboardUpdates(
        steamid: String,
        mapName: String,
        recordId: Uuid,
        timeMs: Long,
        gochecks: Int,
    ): Triple<Boolean, Boolean, Boolean> =
        if (gochecks == 0) {
            val isPbPro = updateBestPro(steamid, mapName, recordId, timeMs)
            val isGlobalBestPro = isPbPro && updateGlobalBestTime(mapName, "pro", recordId, timeMs)
            Triple(isPbPro, false, isGlobalBestPro)
        } else {
            val isPbNub = updateBestNub(steamid, mapName, recordId, timeMs)
            val isGlobalBestNub = isPbNub && updateGlobalBestTime(mapName, "nub", recordId, timeMs)
            Triple(isPbNub, isGlobalBestNub, false)
        }

    private fun isUniqueConstraintViolation(t: Throwable): Boolean {
        var x: Throwable? = t
        while (x != null) {
            if (x is SQLException && x.sqlState == "23505") return true
            val name = x::class.java.name
            if (name == "org.h2.jdbc.JdbcSQLIntegrityConstraintViolationException") {
                val m = x.message ?: return false
                if (m.contains("Unique", ignoreCase = true) || m.contains("unique", ignoreCase = true)) return true
            }
            x = x.cause
        }
        return false
    }

    private fun updateBestNub(steamid: String, mapName: String, recordId: Uuid, timeMs: Long): Boolean =
        updateBestTable(
            table = BestNubRecordsTable,
            steamidCol = BestNubRecordsTable.playerSteamid,
            mapNameCol = BestNubRecordsTable.mapName,
            recordIdCol = BestNubRecordsTable.recordId,
            steamid = steamid, mapName = mapName, recordId = recordId, timeMs = timeMs,
        )

    private fun updateBestPro(steamid: String, mapName: String, recordId: Uuid, timeMs: Long): Boolean =
        updateBestTable(
            table = BestProRecordsTable,
            steamidCol = BestProRecordsTable.playerSteamid,
            mapNameCol = BestProRecordsTable.mapName,
            recordIdCol = BestProRecordsTable.recordId,
            steamid = steamid, mapName = mapName, recordId = recordId, timeMs = timeMs,
        )

    private fun updateBestTable(
        table: Table,
        steamidCol: Column<String>,
        mapNameCol: Column<String>,
        recordIdCol: Column<Uuid>,
        steamid: String,
        mapName: String,
        recordId: Uuid,
        timeMs: Long,
    ): Boolean {
        val existing = table.selectAll()
            .where { (steamidCol eq steamid) and (mapNameCol eq mapName) }
            .forUpdate()
            .singleOrNull()

        if (existing == null) {
            table.insert {
                it[steamidCol] = steamid
                it[mapNameCol] = mapName
                it[recordIdCol] = recordId
            }
            return true
        }

        val existingTime = MapRecordsTable
            .selectAll()
            .where { MapRecordsTable.id eq existing[recordIdCol] }
            .single()[MapRecordsTable.timeMs]

        if (timeMs < existingTime) {
            table.update({ (steamidCol eq steamid) and (mapNameCol eq mapName) }) {
                it[recordIdCol] = recordId
            }
            return true
        }
        return false
    }

    private fun updateGlobalBestTime(mapName: String, category: String, recordId: Uuid, timeMs: Long): Boolean {
        val existing = GlobalBestTimesTable
            .selectAll()
            .where { (GlobalBestTimesTable.mapName eq mapName) and (GlobalBestTimesTable.category eq category) }
            .forUpdate()
            .singleOrNull()

        if (existing == null) {
            GlobalBestTimesTable.insert {
                it[GlobalBestTimesTable.mapName] = mapName
                it[GlobalBestTimesTable.category] = category
                it[GlobalBestTimesTable.recordId] = recordId
            }
            return true
        }

        val existingTime = MapRecordsTable
            .selectAll()
            .where { MapRecordsTable.id eq existing[GlobalBestTimesTable.recordId] }
            .single()[MapRecordsTable.timeMs]

        if (timeMs < existingTime) {
            GlobalBestTimesTable.update({ (GlobalBestTimesTable.mapName eq mapName) and (GlobalBestTimesTable.category eq category) }) {
                it[GlobalBestTimesTable.recordId] = recordId
            }
            return true
        }
        return false
    }

    private suspend fun emitEvents(result: LeaderboardResult, payload: AddRecordPayload, serverId: Int) {
        eventBus.emit(
            KzEvent.NewRecord(
                result.recordId,
                payload.steamid,
                payload.mapName,
                payload.timeMs,
                payload.checkpoints,
                payload.gochecks,
            ),
        )
        if (result.isGlobalBestNub) {
            eventBus.emit(KzEvent.NewGlobalBestTime(result.recordId, payload.steamid, payload.mapName, payload.timeMs, "nub"))
        }
        if (result.isGlobalBestPro) {
            eventBus.emit(KzEvent.NewGlobalBestTime(result.recordId, payload.steamid, payload.mapName, payload.timeMs, "pro"))
        }

        auditLogger.log("RECORD_SUBMITTED", serverId, buildJsonObject {
            put("record_id", result.recordId.toString())
            put("steamid", payload.steamid)
            put("map_name", payload.mapName)
            put("time_ms", payload.timeMs)
            put("checkpoints", payload.checkpoints)
            put("gochecks", payload.gochecks)
            put("is_pb", result.isPb)
        })
    }
}
