package kz.global.api.domain.records

import kz.global.api.auth.lockActiveGameServer
import kz.global.api.db.tables.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import kotlin.uuid.Uuid

data class RecordSnapshot(
    val id: Uuid,
    val playerSteamid: String,
    val mapName: String,
    val timeMs: Long,
    val gochecks: Int,
    val localUid: String,
    val flagged: Boolean,
    val replayR2Key: String?,
    val leaderboardPending: Boolean = false,
)

data class RepairResult(
    val mapName: String,
    val recordId: Uuid,
    val localUid: String,
    val previousGlobalBestProId: Uuid?,
    val previousGlobalBestNubId: Uuid?,
    val newGlobalBestProId: Uuid?,
    val newGlobalBestNubId: Uuid?,
    val invalidated: Boolean,
) {
    val globalBestProChanged: Boolean get() = previousGlobalBestProId != newGlobalBestProId
    val globalBestNubChanged: Boolean get() = previousGlobalBestNubId != newGlobalBestNubId
    val globalBestChanged: Boolean get() = globalBestProChanged || globalBestNubChanged
}

/** Acquire the server lock before the map lock for game-server writes. */
internal fun lockActiveRecordServer(recordId: Uuid): Boolean {
    val serverId = MapRecordsTable.select(MapRecordsTable.serverId)
        .where { MapRecordsTable.id eq recordId }
        .singleOrNull()?.get(MapRecordsTable.serverId) ?: return false
    return lockActiveGameServer(serverId)
}

/** Acquire the map lock before touching any of its leaderboard rows. */
internal fun lockRecordMap(recordId: Uuid): Boolean {
    val mapName = MapRecordsTable.select(MapRecordsTable.mapName)
        .where { MapRecordsTable.id eq recordId }
        .singleOrNull()?.get(MapRecordsTable.mapName) ?: return false
    return MapsTable.select(MapsTable.name).where { MapsTable.name eq mapName }.forUpdate().singleOrNull() != null
}

class LeaderboardRepairService {

    fun captureGlobalBestIds(mapName: String): Pair<Uuid?, Uuid?> =
        globalBestRunId(mapName, "pro") to globalBestRunId(mapName, "nub")

    /**
     * Rebuilds the affected player PB and both global best time categories for the record's map.
     * Must run inside an active transaction after the record mutation.
     *
     * @param previousGlobalBestProId ID of the Pro global best run before mutation (capture before delete/patch)
     * @param previousGlobalBestNubId ID of the Nub global best run before mutation
     */
    fun repairForRecord(
        snapshot: RecordSnapshot,
        invalidated: Boolean,
        previousGlobalBestProId: Uuid? = captureGlobalBestIds(snapshot.mapName).first,
        previousGlobalBestNubId: Uuid? = captureGlobalBestIds(snapshot.mapName).second,
    ): RepairResult {
        recomputePlayerBest(snapshot.playerSteamid, snapshot.mapName, isPro = true)
        recomputePlayerBest(snapshot.playerSteamid, snapshot.mapName, isPro = false)
        recomputeGlobalBestTime(snapshot.mapName, "pro")
        recomputeGlobalBestTime(snapshot.mapName, "nub")

        val (newPro, newNub) = captureGlobalBestIds(snapshot.mapName)

        return RepairResult(
            mapName = snapshot.mapName,
            recordId = snapshot.id,
            localUid = snapshot.localUid,
            previousGlobalBestProId = previousGlobalBestProId,
            previousGlobalBestNubId = previousGlobalBestNubId,
            newGlobalBestProId = newPro,
            newGlobalBestNubId = newNub,
            invalidated = invalidated,
        )
    }

    fun recomputePlayerBest(steamid: String, mapName: String, isPro: Boolean) {
        val fastest = findFastestEligible(mapName, steamid, isPro) ?: run {
            if (isPro) {
                BestProRecordsTable.deleteWhere {
                    (BestProRecordsTable.playerSteamid eq steamid) and
                        (BestProRecordsTable.mapName eq mapName)
                }
            } else {
                BestNubRecordsTable.deleteWhere {
                    (BestNubRecordsTable.playerSteamid eq steamid) and
                        (BestNubRecordsTable.mapName eq mapName)
                }
            }
            return
        }

        val recordId = fastest[MapRecordsTable.id]
        if (isPro) {
            val existing = BestProRecordsTable
                .selectAll()
                .where {
                    (BestProRecordsTable.playerSteamid eq steamid) and
                        (BestProRecordsTable.mapName eq mapName)
                }
                .singleOrNull()
            if (existing == null) {
                BestProRecordsTable.insert {
                    it[BestProRecordsTable.playerSteamid] = steamid
                    it[BestProRecordsTable.mapName] = mapName
                    it[BestProRecordsTable.recordId] = recordId
                }
            } else {
                BestProRecordsTable.update({
                    (BestProRecordsTable.playerSteamid eq steamid) and
                        (BestProRecordsTable.mapName eq mapName)
                }) {
                    it[BestProRecordsTable.recordId] = recordId
                }
            }
        } else {
            val existing = BestNubRecordsTable
                .selectAll()
                .where {
                    (BestNubRecordsTable.playerSteamid eq steamid) and
                        (BestNubRecordsTable.mapName eq mapName)
                }
                .singleOrNull()
            if (existing == null) {
                BestNubRecordsTable.insert {
                    it[BestNubRecordsTable.playerSteamid] = steamid
                    it[BestNubRecordsTable.mapName] = mapName
                    it[BestNubRecordsTable.recordId] = recordId
                }
            } else {
                BestNubRecordsTable.update({
                    (BestNubRecordsTable.playerSteamid eq steamid) and
                        (BestNubRecordsTable.mapName eq mapName)
                }) {
                    it[BestNubRecordsTable.recordId] = recordId
                }
            }
        }
    }

    fun recomputeGlobalBestTime(mapName: String, category: String) {
        val isPro = category == "pro"
        val existing = globalBestRunId(mapName, category)
        val fastest = findFastestEligible(mapName, playerSteamid = null, isPro = isPro, incumbent = existing) ?: run {
            GlobalBestTimesTable.deleteWhere {
                (GlobalBestTimesTable.mapName eq mapName) and
                    (GlobalBestTimesTable.category eq category)
            }
            return
        }

        val recordId = fastest[MapRecordsTable.id]
        if (existing == null) {
            GlobalBestTimesTable.insert {
                it[GlobalBestTimesTable.mapName] = mapName
                it[GlobalBestTimesTable.category] = category
                it[GlobalBestTimesTable.recordId] = recordId
            }
        } else {
            GlobalBestTimesTable.update({
                (GlobalBestTimesTable.mapName eq mapName) and
                    (GlobalBestTimesTable.category eq category)
            }) {
                it[GlobalBestTimesTable.recordId] = recordId
            }
        }
    }

    private fun globalBestRunId(mapName: String, category: String): Uuid? =
        GlobalBestTimesTable
            .selectAll()
            .where {
                (GlobalBestTimesTable.mapName eq mapName) and
                    (GlobalBestTimesTable.category eq category)
            }
            .singleOrNull()
            ?.get(GlobalBestTimesTable.recordId)

    private fun findFastestEligible(
        mapName: String,
        playerSteamid: String?,
        isPro: Boolean,
        incumbent: Uuid? = null,
    ): ResultRow? {
        val gocheckFilter = if (isPro) {
            MapRecordsTable.gochecks eq 0
        } else {
            MapRecordsTable.gochecks greater 0
        }

        var condition: Op<Boolean> =
            (MapRecordsTable.mapName eq mapName) and
                MapRecordsTable.leaderboardEligible() and
                gocheckFilter

        if (playerSteamid != null) {
            condition = condition and (MapRecordsTable.playerSteamid eq playerSteamid)
        }

        return MapRecordsTable
            .selectAll()
            .where { condition }
            .orderBy(MapRecordsTable.timeMs)
            .apply {
                // Normal publication only replaces a global best time on a strict improvement.
                if (incumbent != null) orderBy(MapRecordsTable.id eq incumbent, SortOrder.DESC)
                if (playerSteamid == null) orderBy(MapRecordsTable.createdAt).orderBy(MapRecordsTable.id)
            }
            .limit(1)
            .singleOrNull()
    }
}
