package kz.global.api.domain.records

import kz.global.api.api.PatchRecordRequest
import kz.global.api.api.RecordEntry
import kz.global.api.api.RecordsPageResponse
import kz.global.api.db.tables.MapRecordsTable
import kz.global.api.db.tables.PlayersTable
import kz.global.api.domain.broadcast.BroadcastService
import kz.global.api.domain.replays.KrpValidation
import kz.global.api.domain.replays.ReplayIdentity
import kz.global.api.domain.replays.ReplayService
import kz.global.api.events.AuditLogger
import kz.global.api.events.KzEvent
import kz.global.api.events.KzEventBus
import kz.global.api.metrics.KzMetrics
import kz.global.api.security.AdminActor
import kz.global.api.security.WsPayloadValidator
import kz.global.api.storage.R2Client
import kz.global.api.util.RecordTimeParser
import kz.global.api.ws.DelRecordNotifyPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid

data class AdminRecordFilters(
    val page: Int = 0,
    val size: Int = 20,
    val search: String? = null,
    val hasReplay: Boolean? = null,
    val flagged: Boolean? = null,
    val map: String? = null,
)

sealed class AdminRecordMutationResult {
    data class Deleted(val repair: RepairResult, val replayR2Key: String?) : AdminRecordMutationResult()
    data class Patched(val repair: RepairResult?) : AdminRecordMutationResult()
    data object ReplayRejected : AdminRecordMutationResult()
    data object NotFound : AdminRecordMutationResult()
}

class RecordAdminService(
    private val repairService: LeaderboardRepairService,
    private val replayService: ReplayService,
    private val r2Client: R2Client,
    private val auditLogger: AuditLogger,
    private val eventBus: KzEventBus,
    private val broadcastService: BroadcastService,
    private val metrics: KzMetrics,
    private val applicationScope: CoroutineScope,
) {

    private val log = LoggerFactory.getLogger(RecordAdminService::class.java)

    suspend fun list(filters: AdminRecordFilters): RecordsPageResponse = suspendTransaction {
        val page = filters.page.coerceAtLeast(0)
        val size = filters.size.coerceIn(1, 100)
        val offset = page.toLong() * size

        val whereOp = buildWhere(filters)
        val base = MapRecordsTable.innerJoin(
            PlayersTable,
            { MapRecordsTable.playerSteamid },
            { PlayersTable.steamid },
        )

        val totalCount = if (whereOp != null) {
            base.selectAll().where { whereOp }.count()
        } else {
            base.selectAll().count()
        }

        val query = if (whereOp != null) {
            base.selectAll().where { whereOp }
        } else {
            base.selectAll()
        }

        val items = query
            .orderBy(MapRecordsTable.createdAt, SortOrder.DESC)
            .limit(size)
            .offset(offset)
            .map { row ->
                val replayKey = row[MapRecordsTable.replayR2Key]
                RecordEntry(
                    id = row[MapRecordsTable.id].toString(),
                    playerSteamid = row[MapRecordsTable.playerSteamid],
                    playerNickname = row[PlayersTable.lastNickname],
                    mapName = row[MapRecordsTable.mapName],
                    timeMs = row[MapRecordsTable.timeMs],
                    checkpoints = row[MapRecordsTable.checkpoints],
                    gochecks = row[MapRecordsTable.gochecks],
                    flagged = row[MapRecordsTable.flagged],
                    flagReason = row[MapRecordsTable.flagReason],
                    reviewed = row[MapRecordsTable.reviewed],
                    hasReplay = replayKey != null,
                    createdAt = row[MapRecordsTable.createdAt].toString(),
                )
            }

        val totalPages = if (totalCount == 0L) {
            0
        } else {
            ((totalCount + size - 1) / size).toInt()
        }

        RecordsPageResponse(
            items = items,
            page = page,
            totalPages = totalPages,
            totalCount = totalCount,
        )
    }

    suspend fun deleteRecord(recordId: Uuid, actor: String? = null): AdminRecordMutationResult {
        val outcome = suspendTransaction {
            if (!lockRecordMap(recordId)) return@suspendTransaction null
            val snapshot = loadSnapshot(recordId) ?: return@suspendTransaction null
            val (prevPro, prevNub) = repairService.captureGlobalBestIds(snapshot.mapName)

            MapRecordsTable.deleteWhere { MapRecordsTable.id eq recordId }

            val repair = repairService.repairForRecord(
                snapshot,
                invalidated = true,
                previousGlobalBestProId = prevPro,
                previousGlobalBestNubId = prevNub,
            )
            Triple(snapshot, repair, snapshot.replayR2Key)
        } ?: return AdminRecordMutationResult.NotFound

        val (_, repair, r2Key) = outcome

        runPostCommitEffects(
            repair = repair,
            sendInvalidationNotify = true,
            auditEvent = "RECORD_DELETED",
            auditExtra = AdminActor.withActor(
                buildJsonObject { put("record_id", recordId.toString()) },
                actor,
            ),
        )

        r2Key?.let { key ->
            runCatching { r2Client.delete(key) }
                .onFailure { log.warn("Failed to delete R2 replay {}: {}", key, it.message) }
        }

        return AdminRecordMutationResult.Deleted(repair, r2Key)
    }

    // Do not hold the map lock during object storage I/O or decompression.
    private suspend fun revalidateEvidence(recordId: Uuid): String? {
        val row = suspendTransaction {
            MapRecordsTable.selectAll().where {
                (MapRecordsTable.id eq recordId) and MapRecordsTable.flagReason.isNotNull()
            }.singleOrNull()
        } ?: return null
        val key = row[MapRecordsTable.replayR2Key] ?: return null
        val identity = ReplayIdentity(
            row[MapRecordsTable.playerSteamid], row[MapRecordsTable.mapName],
            row[MapRecordsTable.checkpoints], row[MapRecordsTable.gochecks],
        )
        val result = replayService.validateReplay(identity) { r2Client.get(key) }
        return key.takeIf { result is KrpValidation.Accepted }
    }

    suspend fun patchRecord(recordId: Uuid, req: PatchRecordRequest, actor: String? = null): AdminRecordMutationResult {
        if (req.flagged == null && req.reviewed == null && req.timeMs == null) {
            val exists = suspendTransaction {
                MapRecordsTable.selectAll().where { MapRecordsTable.id eq recordId }.count() > 0
            }
            return if (exists) AdminRecordMutationResult.Patched(null) else AdminRecordMutationResult.NotFound
        }

        val verifiedKey = if (req.flagged == false) revalidateEvidence(recordId) else null
        val outcome = suspendTransaction {
            if (!lockRecordMap(recordId)) return@suspendTransaction null
            val snapshot = loadSnapshot(recordId) ?: return@suspendTransaction null
            val (prevPro, prevNub) = repairService.captureGlobalBestIds(snapshot.mapName)

            // Manual flags have no rejection reason. Otherwise require the exact verified object.
            val updated = MapRecordsTable.update({
                val target = MapRecordsTable.id eq recordId
                when {
                    req.flagged != false -> target
                    verifiedKey == null -> target and MapRecordsTable.flagReason.isNull()
                    else -> target and (MapRecordsTable.replayR2Key eq verifiedKey)
                }
            }) {
                if (req.flagged != null) it[flagged] = req.flagged
                if (req.flagged == false) it[flagReason] = null
                if (req.reviewed != null) it[reviewed] = req.reviewed
                if (req.timeMs != null) it[timeMs] = req.timeMs
            }

            if (updated == 0) return@suspendTransaction snapshot to AdminRecordMutationResult.ReplayRejected

            val needsRepair = req.flagged != null || req.timeMs != null
            val repair = if (needsRepair) {
                val invalidated = req.flagged == true
                repairService.repairForRecord(
                    snapshot,
                    invalidated = invalidated,
                    previousGlobalBestProId = prevPro,
                    previousGlobalBestNubId = prevNub,
                )
            } else {
                null
            }

            snapshot to AdminRecordMutationResult.Patched(repair)
        } ?: return AdminRecordMutationResult.NotFound

        val (snapshot, result) = outcome
        if (result !is AdminRecordMutationResult.Patched) return result
        val repair = result.repair
        val newFlagged = req.flagged

        if (newFlagged == true && !snapshot.flagged) {
            metrics.flaggedRecords.increment()
        }

        if (repair != null) {
            // A time correction can leave the same run in first place, with no new global best time event.
            if (req.timeMs != null && req.timeMs != snapshot.timeMs && !repair.globalBestChanged &&
                (recordId == repair.newGlobalBestProId || recordId == repair.newGlobalBestNubId)
            ) {
                refreshMapInfo(repair.mapName)
            }
            val sendNotify = !snapshot.flagged && newFlagged == true
            runPostCommitEffects(
                repair = repair,
                // A deletion notification would cancel the pending evidence upload in cs16kz.
                sendInvalidationNotify = sendNotify && !snapshot.leaderboardPending,
                auditEvent = "RECORD_PATCHED",
                auditExtra = AdminActor.withActor(
                    buildJsonObject {
                        put("record_id", recordId.toString())
                        req.flagged?.let { put("flagged", it) }
                        req.reviewed?.let { put("reviewed", it) }
                        req.timeMs?.let { put("time_ms", it) }
                    },
                    actor,
                ),
            )
        } else {
            auditLogger.log(
                "RECORD_PATCHED",
                null,
                AdminActor.withActor(
                    buildJsonObject {
                        put("record_id", recordId.toString())
                        req.reviewed?.let { put("reviewed", it) }
                    },
                    actor,
                ),
            )
        }

        return result
    }

    private suspend fun runPostCommitEffects(
        repair: RepairResult,
        sendInvalidationNotify: Boolean,
        auditEvent: String,
        auditExtra: kotlinx.serialization.json.JsonObject,
    ) {
        auditLogger.log(auditEvent, null, auditExtra)

        if (repair.globalBestChanged) {
            emitGlobalBestEvents(repair)
        }

        if (sendInvalidationNotify) {
            broadcastInvalidation(repair)
        }

        applicationScope.launch {
            runCatching { replayService.pruneReplaysOutsideTop10(repair.mapName, "pro") }
                .onFailure { log.warn("Replay prune failed for {} pro: {}", repair.mapName, it.message) }
            runCatching { replayService.pruneReplaysOutsideTop10(repair.mapName, "nub") }
                .onFailure { log.warn("Replay prune failed for {} nub: {}", repair.mapName, it.message) }
        }
    }

    private suspend fun refreshMapInfo(mapName: String) {
        try {
            broadcastService.broadcastMapInfo(mapName)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Failed to broadcast map info for {}", mapName, e)
        }
    }

    private suspend fun emitGlobalBestEvents(repair: RepairResult) {
        // There is no new winner to announce when a category becomes empty.
        if ((repair.globalBestProChanged && repair.newGlobalBestProId == null) ||
            (repair.globalBestNubChanged && repair.newGlobalBestNubId == null)
        ) {
            refreshMapInfo(repair.mapName)
        }
        if (repair.globalBestProChanged && repair.newGlobalBestProId != null) {
            loadRecordForEvent(repair.newGlobalBestProId)?.let { (steamid, timeMs) ->
                runCatching {
                    eventBus.emit(
                        KzEvent.NewGlobalBestTime(repair.newGlobalBestProId, steamid, repair.mapName, timeMs, "pro"),
                    )
                }.onFailure { log.warn("Failed to emit pro global best time event: {}", it.message) }
            }
        }
        if (repair.globalBestNubChanged && repair.newGlobalBestNubId != null) {
            loadRecordForEvent(repair.newGlobalBestNubId)?.let { (steamid, timeMs) ->
                runCatching {
                    eventBus.emit(
                        KzEvent.NewGlobalBestTime(repair.newGlobalBestNubId, steamid, repair.mapName, timeMs, "nub"),
                    )
                }.onFailure { log.warn("Failed to emit nub global best time event: {}", it.message) }
            }
        }
    }

    private suspend fun broadcastInvalidation(repair: RepairResult) {
        if (WsPayloadValidator.validateMapName(repair.mapName) != null) return
        if (WsPayloadValidator.validateLocalUid(repair.localUid) != null) return

        val payload = DelRecordNotifyPayload(
            recordId = repair.recordId.toString(),
            mapName = repair.mapName,
            localUid = repair.localUid,
        )
        runCatching { broadcastService.broadcastRecordInvalidated(repair.mapName, payload) }
            .onFailure { log.warn("Failed to broadcast record invalidation: {}", it.message) }
    }

    private suspend fun loadRecordForEvent(recordId: Uuid): Pair<String, Long>? = suspendTransaction {
        MapRecordsTable
            .selectAll()
            .where { MapRecordsTable.id eq recordId }
            .singleOrNull()
            ?.let { it[MapRecordsTable.playerSteamid] to it[MapRecordsTable.timeMs] }
    }

    private fun loadSnapshot(recordId: Uuid): RecordSnapshot? =
        MapRecordsTable
            .selectAll()
            .where { MapRecordsTable.id eq recordId }
            .singleOrNull()
            ?.let { row ->
                RecordSnapshot(
                    id = row[MapRecordsTable.id],
                    playerSteamid = row[MapRecordsTable.playerSteamid],
                    mapName = row[MapRecordsTable.mapName],
                    timeMs = row[MapRecordsTable.timeMs],
                    gochecks = row[MapRecordsTable.gochecks],
                    localUid = row[MapRecordsTable.localUid],
                    flagged = row[MapRecordsTable.flagged],
                    replayR2Key = row[MapRecordsTable.replayR2Key],
                    leaderboardPending = row[MapRecordsTable.leaderboardPending],
                )
            }

    private fun buildWhere(filters: AdminRecordFilters): Op<Boolean>? {
        val parts = mutableListOf<Op<Boolean>>()

        if (filters.flagged == true) {
            parts += MapRecordsTable.flagged eq true
        }

        filters.map?.trim()?.takeIf { it.isNotEmpty() }?.let { mapName ->
            parts += MapRecordsTable.mapName eq mapName
        }

        when (filters.hasReplay) {
            true -> parts += MapRecordsTable.replayR2Key.isNotNull()
            false -> parts += MapRecordsTable.replayR2Key.isNull()
            null -> {}
        }

        filters.search?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val escaped = escapeLike(raw)
            val pattern = "%$escaped%"
            val textMatch = (MapRecordsTable.mapName like pattern) or
                (MapRecordsTable.playerSteamid like pattern) or
                (PlayersTable.lastNickname like pattern)

            val parsedTimeMs = RecordTimeParser.parseToMs(raw)
            parts += if (parsedTimeMs != null) {
                textMatch or (MapRecordsTable.timeMs eq parsedTimeMs)
            } else {
                textMatch
            }
        }

        return parts.reduceOrNull { acc, op -> acc and op }
    }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
}
