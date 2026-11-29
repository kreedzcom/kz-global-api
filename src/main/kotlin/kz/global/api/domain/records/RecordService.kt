package kz.global.api.domain.records

import kz.global.api.auth.lockActiveGameServer
import kz.global.api.config.SecurityConfig
import kz.global.api.db.tables.*
import kz.global.api.domain.players.PlayerBanService
import kz.global.api.domain.maps.MapWhitelist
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
    data object MapApprovalObsolete : RecordResult()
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
    val isWrNub: Boolean,
    val isWrPro: Boolean,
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
        if (playerBanService.isBanned(payload.steamid)) {
            metrics.recordRejected(RecordRejectReason.BANNED)
            return RecordResult.Rejected("Player is banned")
        }

        val result = persistRecord(serverId, pluginVersionId, payload)
        if (result is RecordResult.Duplicate) metrics.recordRejected(RecordRejectReason.DUPLICATE)
        return result
    }

    suspend fun finalizePendingLeaderboard(recordId: Uuid, stagedReplayKey: String): Boolean = withContext(ioDispatcher) {
        val finalized = suspendTransaction {
            if (!lockActiveRecordServer(recordId)) return@suspendTransaction null
            if (!lockRecordMap(recordId)) return@suspendTransaction null
            val row = MapRecordsTable
                .selectAll()
                .where { MapRecordsTable.id eq recordId }
                .singleOrNull()
                ?: return@suspendTransaction null

            if (!MapWhitelist.acceptsReplay(row) || row[MapRecordsTable.flagged]) return@suspendTransaction null
            if (!row[MapRecordsTable.leaderboardPending]) return@suspendTransaction null
            if (row[MapRecordsTable.replayR2Key] != null) return@suspendTransaction null

            val localUid = row[MapRecordsTable.localUid]
            val steamid = row[MapRecordsTable.playerSteamid]
            val mapName = row[MapRecordsTable.mapName]
            val timeMs = row[MapRecordsTable.timeMs]
            val gochecks = row[MapRecordsTable.gochecks]
            val serverId = row[MapRecordsTable.serverId]
            val checkpoints = row[MapRecordsTable.checkpoints]

            val (isPb, isWrNub, isWrPro) = applyLeaderboardUpdates(steamid, mapName, recordId, timeMs, gochecks)

            MapRecordsTable.update({ MapRecordsTable.id eq recordId }) {
                it[leaderboardPending] = false
                it[replayR2Key] = stagedReplayKey
            }

            if (isWrNub || isWrPro) metrics.worldRecords.increment()

            Triple(
                LeaderboardResult(recordId, isPb, isWrNub, isWrPro),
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
                if (!MapWhitelist.acceptsReplay(row) || row[MapRecordsTable.replayR2Key] != null ||
                    (!row[MapRecordsTable.leaderboardPending] && !row[MapRecordsTable.flagged])
                ) return@suspendTransaction FlagOutcome.Missing

                MapRecordsTable.update({ MapRecordsTable.id eq recordId }) {
                    it[replayR2Key] = stagedReplayKey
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

    private fun checkWrImprovementRatio(payload: AddRecordPayload): String? {
        val ratio = security.maxWrImprovementRatio ?: return null
        if (ratio <= 0.0 || ratio >= 1.0) return null

        val category = if (payload.gochecks == 0) "pro" else "nub"
        val wr = WorldRecordsTable
            .select(WorldRecordsTable.recordId)
            .where {
                (WorldRecordsTable.mapName eq payload.mapName) and (WorldRecordsTable.category eq category)
            }
            .singleOrNull() ?: return null
        val existingWrTime = MapRecordsTable
            .select(MapRecordsTable.timeMs)
            .where { MapRecordsTable.id eq wr[WorldRecordsTable.recordId] }
            .singleOrNull()?.get(MapRecordsTable.timeMs) ?: return null

        val minAllowed = (existingWrTime * (1.0 - ratio)).toLong()
        if (payload.timeMs < minAllowed) {
            return "Time improves WR by more than allowed ratio"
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
            existing[MapRecordsTable.gochecks] == payload.gochecks &&
            existing[MapRecordsTable.approvalGeneration] == payload.approvalGeneration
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
    ): RecordResult = withContext(ioDispatcher) {
        val sample = Timer.start()
        try {
            suspendTransaction {
                if (!lockActiveGameServer(serverId)) return@suspendTransaction RecordResult.ServerInactive
                if (!MapWhitelist.lockMap(payload.mapName)) return@suspendTransaction RecordResult.MapApprovalObsolete
                val generation = MapWhitelist.generation(payload.mapName, payload.bsp)
                if (generation == null || generation != payload.approvalGeneration) {
                    return@suspendTransaction RecordResult.MapApprovalObsolete
                }
                findDuplicate(serverId, payload)?.let { return@suspendTransaction it }
                checkWrImprovementRatio(payload)?.let {
                    metrics.recordRejected(RecordRejectReason.WR_RATIO)
                    return@suspendTransaction RecordResult.Rejected(it)
                }

                val sha = checkNotNull(payload.bsp).sha256
                val minTime = MapWhitelist.revision(payload.mapName, sha)?.get(MapRevisionsTable.minTimeMs)

                if (minTime != null && payload.timeMs < minTime) {
                    metrics.recordRejected(RecordRejectReason.BELOW_MIN_TIME)
                    log.warn("Rejected: {}ms below minimum {}ms for map {}", payload.timeMs, minTime, payload.mapName)
                    return@suspendTransaction RecordResult.Rejected("Time below map minimum")
                }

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
                    it[bspSha256] = sha
                    it[approvalGeneration] = generation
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
            suspendTransaction {
                if (!lockActiveGameServer(serverId)) return@suspendTransaction RecordResult.ServerInactive
                val generation = if (MapWhitelist.lockMap(payload.mapName)) MapWhitelist.generation(payload.mapName, payload.bsp) else null
                if (generation == null || generation != payload.approvalGeneration) return@suspendTransaction RecordResult.MapApprovalObsolete
                findDuplicate(serverId, payload)
            } ?: throw e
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
            val isWrPro = isPbPro && updateWorldRecord(mapName, "pro", recordId, timeMs)
            Triple(isPbPro, false, isWrPro)
        } else {
            val isPbNub = updateBestNub(steamid, mapName, recordId, timeMs)
            val isWrNub = isPbNub && updateWorldRecord(mapName, "nub", recordId, timeMs)
            Triple(isPbNub, isWrNub, false)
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

    private fun updateWorldRecord(mapName: String, category: String, recordId: Uuid, timeMs: Long): Boolean {
        val existing = WorldRecordsTable
            .selectAll()
            .where { (WorldRecordsTable.mapName eq mapName) and (WorldRecordsTable.category eq category) }
            .forUpdate()
            .singleOrNull()

        if (existing == null) {
            WorldRecordsTable.insert {
                it[WorldRecordsTable.mapName] = mapName
                it[WorldRecordsTable.category] = category
                it[WorldRecordsTable.recordId] = recordId
            }
            return true
        }

        val existingTime = MapRecordsTable
            .selectAll()
            .where { MapRecordsTable.id eq existing[WorldRecordsTable.recordId] }
            .single()[MapRecordsTable.timeMs]

        if (timeMs < existingTime) {
            WorldRecordsTable.update({ (WorldRecordsTable.mapName eq mapName) and (WorldRecordsTable.category eq category) }) {
                it[WorldRecordsTable.recordId] = recordId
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
        if (result.isWrNub) eventBus.emit(KzEvent.NewWorldRecord(result.recordId, payload.steamid, payload.mapName, payload.timeMs, "nub"))
        if (result.isWrPro) eventBus.emit(KzEvent.NewWorldRecord(result.recordId, payload.steamid, payload.mapName, payload.timeMs, "pro"))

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
