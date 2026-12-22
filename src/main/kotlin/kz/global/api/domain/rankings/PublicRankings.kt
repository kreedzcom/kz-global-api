package kz.global.api.domain.rankings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kz.global.api.db.tables.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class RankedMap(val name: String)

data class RankedMapList(val items: List<RankedMap>, val totalCount: Long)

@Serializable
data class RankedPlayer(val steamid: String, val nickname: String)

@Serializable
data class RankedRun(
    val id: String,
    val map: String,
    val category: String,
    val steamid: String,
    val nickname: String,
    @SerialName("time_ms") val timeMs: Long,
    val checkpoints: Int,
    val gochecks: Int,
    @SerialName("has_replay") val hasReplay: Boolean,
    @SerialName("submitted_at") val submittedAt: String? = null,
    @SerialName("is_global_best_time") val isGlobalBestTime: Boolean? = null,
)

@Serializable
data class RecordDetail(
    val id: String,
    val map: String,
    val category: String,
    val steamid: String,
    val nickname: String,
    @SerialName("time_ms") val timeMs: Long,
    val checkpoints: Int,
    val gochecks: Int,
    @SerialName("has_replay") val hasReplay: Boolean,
    @SerialName("community_name") val communityName: String?,
)

@Serializable
data class RankedOverview(
    @SerialName("ranked_maps") val rankedMaps: Long,
    @SerialName("ranked_players") val rankedPlayers: Long,
    @SerialName("global_best_times") val globalBestTimes: Long,
    @SerialName("global_best_time_replays") val globalBestTimeReplays: Long,
)

class PublicRankings {
    private val globalBests = GlobalBestTimesTable
    private val runs = MapRecordsTable
    private val players = PlayersTable

    private suspend fun <T> read(block: () -> T): T = withContext(Dispatchers.IO) {
        suspendTransaction {
            queryTimeout = 2
            maxAttempts = 1
            block()
        }
    }

    private fun eligibleGlobalBestTimes() = (globalBests innerJoin runs)
        .select(globalBests.mapName)
        .where { runs.leaderboardEligible() }

    suspend fun overview(): RankedOverview = read {
        val mapCount = globalBests.mapName.countDistinct()
        val recordCount = globalBests.recordId.count()
        val replayCount = runs.replayR2Key.count()
        val totals = (globalBests innerJoin runs).select(mapCount, recordCount, replayCount)
            .where { runs.leaderboardEligible() }.single()
        RankedOverview(totals[mapCount], rankedPlayers().count(), totals[recordCount], totals[replayCount])
    }

    suspend fun maps(after: String?, count: Int, offset: Long): RankedMapList = read {
        val total = eligibleGlobalBestTimes().withDistinct().count()
        if (offset >= total) return@read RankedMapList(emptyList(), total)
        val items = eligibleGlobalBestTimes().withDistinct()
            .apply { if (after != null) andWhere { globalBests.mapName greater after } }
            .orderBy(globalBests.mapName).limit(count).offset(offset).map { RankedMap(it[globalBests.mapName]) }
        RankedMapList(items, total)
    }

    suspend fun globalBestTimes(
        map: String?, category: String?, after: List<String>, count: Int, replaysOnly: Boolean = false,
        sort: GlobalBestTimeSort = GlobalBestTimeSort.default,
    ): List<RankedRun> = read {
        (globalBests innerJoin runs innerJoin players).select(runFields() + globalBests.category)
            .where { runs.leaderboardEligible() }
            .apply {
                if (map != null) andWhere { globalBests.mapName eq map }
                if (replaysOnly) andWhere { runs.replayR2Key.isNotNull() }
                if (category != null) andWhere { globalBests.category eq category }
                sort.applyTo(this, after)
            }
            .limit(count).map { run(it, it[globalBests.category]) }
    }

    suspend fun recentReplays(
        map: String?, category: String?, after: List<String>, count: Int, bestOnly: Boolean,
    ): List<RankedRun> = read {
        val source = if (bestOnly) globalBests innerJoin runs innerJoin players else runs innerJoin players
        val mapColumn = if (bestOnly) globalBests.mapName else runs.mapName
        source.select(runFields() + runs.createdAt)
            .where { runs.leaderboardEligible() and runs.replayR2Key.isNotNull() }
            .apply {
                if (map != null) andWhere { mapColumn eq map }
                if (category != null) andWhere {
                    if (bestOnly) globalBests.category eq category
                    else if (category == "pro") runs.gochecks eq 0
                    else runs.gochecks greater 0
                }
                if (after.isNotEmpty()) andWhere {
                    val submittedAt = Instant.parse(after[0])
                    (runs.createdAt less submittedAt) or
                        ((runs.createdAt eq submittedAt) and (runs.id less Uuid.parse(after[1])))
                }
            }
            .orderBy(runs.createdAt to SortOrder.DESC, runs.id to SortOrder.DESC)
            .limit(count)
            .map { run(it, categoryOf(it), it[runs.createdAt].toString()) }
    }

    suspend fun leaderboard(map: String, category: String, after: List<String>, count: Int): List<RankedRun>? = read {
        if (eligibleGlobalBestTimes().andWhere { globalBests.mapName eq map }.limit(1).empty()) return@read null
        val best = if (category == "pro") BestProRecordsTable else BestNubRecordsTable
        val mapColumn = if (category == "pro") BestProRecordsTable.mapName else BestNubRecordsTable.mapName
        (best innerJoin runs).join(players, JoinType.INNER, runs.playerSteamid, players.steamid)
            .select(runFields()).where { (mapColumn eq map) and runs.leaderboardEligible() }
            .apply {
                if (after.isNotEmpty()) andWhere {
                    val time = after[0].toLong()
                    (runs.timeMs greater time) or ((runs.timeMs eq time) and (runs.playerSteamid greater after[1]))
                }
            }
            .orderBy(runs.timeMs to SortOrder.ASC, runs.playerSteamid to SortOrder.ASC)
            .limit(count).map { run(it, category) }
    }

    suspend fun replayKey(map: String, category: String): String? = read {
        (globalBests innerJoin runs).select(runs.replayR2Key)
            .where { (globalBests.mapName eq map) and (globalBests.category eq category) and runs.leaderboardEligible() }
            .singleOrNull()?.get(runs.replayR2Key)
    }

    suspend fun players(after: String?, count: Int): List<RankedPlayer> = read {
        rankedPlayers().apply { if (after != null) andWhere { players.steamid greater after } }
            .orderBy(players.steamid).limit(count)
            .map { RankedPlayer(it[players.steamid], it[players.lastNickname]) }
    }

    private fun rankedPlayers() = players.select(players.steamid, players.lastNickname)
        .where {
            hasBestForPlayer(BestProRecordsTable.recordId, BestProRecordsTable.playerSteamid) or
                hasBestForPlayer(BestNubRecordsTable.recordId, BestNubRecordsTable.playerSteamid)
        }

    private fun hasBestForPlayer(recordId: Column<Uuid>, steamid: Column<String>) = exists(
        (recordId.table innerJoin runs).select(recordId)
            .where { (steamid eq players.steamid) and runs.leaderboardEligible() },
    )

    internal suspend fun playerDirectory(request: PlayerPageRequest) = read {
        PlayerPages.directory(request, rankedPlayers())
    }

    private val categoryOrder = case().When(runs.gochecks eq 0, intLiteral(0)).Else(intLiteral(1))

    private fun bestsQuery(steamid: String, category: String?, details: Boolean): Query {
        val source = runs innerJoin players
        val query = if (details) source.join(globalBests, JoinType.LEFT, runs.id, globalBests.recordId)
            .select(runFields() + runs.createdAt + globalBests.recordId) else source.select(runFields())
        return query
            .where {
                (runs.playerSteamid eq steamid) and runs.leaderboardEligible() and (
                    exists(BestProRecordsTable.select(BestProRecordsTable.recordId)
                        .where { BestProRecordsTable.recordId eq runs.id }) or
                    exists(BestNubRecordsTable.select(BestNubRecordsTable.recordId)
                        .where { BestNubRecordsTable.recordId eq runs.id })
                    )
            }
            .apply {
                if (category != null) andWhere { categoryOrder eq if (category == "pro") 0 else 1 }
            }
    }

    internal suspend fun personalBestPage(steamid: String, category: String?, request: PlayerPageRequest) = read {
        val player = PlayerPages.summary(steamid) ?: return@read request.result<RankedRun>(emptyList(), 0)
        val query = bestsQuery(steamid, category, details = true)
        request.pattern?.let { pattern -> query.andWhere { runs.mapName.lowerCase() like pattern } }
        val total = query.count()
        when (request.column) {
            "time" -> query.orderBy(runs.timeMs, request.direction)
            "submitted_at" -> query.orderBy(runs.createdAt, request.direction)
        }
        val mapOrder = if (request.column == "map") request.direction else SortOrder.ASC
        val items = query.orderBy(runs.mapName to mapOrder, categoryOrder to SortOrder.ASC)
            .limit(request.limit).offset(request.offset).map {
                run(it, categoryOf(it), it[runs.createdAt].toString()).copy(isGlobalBestTime = it.getOrNull(globalBests.recordId) != null)
            }
        request.result(items, total, player)
    }

    suspend fun personalBests(steamid: String, category: String?, after: List<String>, count: Int): List<RankedRun> = read {
        bestsQuery(steamid, category, details = false)
            .apply {
                if (after.isNotEmpty()) andWhere {
                    (runs.mapName greater after[0]) or
                        ((runs.mapName eq after[0]) and (categoryOrder greater if (after[1] == "pro") 0 else 1))
                }
            }
            .orderBy(runs.mapName to SortOrder.ASC, categoryOrder to SortOrder.ASC)
            .limit(count).map { run(it, categoryOf(it)) }
    }

    suspend fun record(id: Uuid): RecordDetail? = read {
        (runs innerJoin players).select(runFields() + runs.communityName)
            .where { (runs.id eq id) and runs.leaderboardEligible() }
            .singleOrNull()?.let { row ->
                val run = run(row, categoryOf(row))
                RecordDetail(run.id, run.map, run.category, run.steamid, run.nickname, run.timeMs,
                    run.checkpoints, run.gochecks, run.hasReplay, row[runs.communityName])
            }
    }

    suspend fun replayKey(id: Uuid): String? = read {
        runs.select(runs.replayR2Key)
            .where { (runs.id eq id) and runs.leaderboardEligible() }
            .singleOrNull()?.get(runs.replayR2Key)
    }

    private fun categoryOf(row: ResultRow) = if (row[runs.gochecks] == 0) "pro" else "nub"

    private fun runFields() = listOf(runs.id, runs.mapName, runs.playerSteamid, players.lastNickname,
        runs.timeMs, runs.checkpoints, runs.gochecks, runs.replayR2Key)

    private fun run(row: ResultRow, category: String, submittedAt: String? = null) = RankedRun(
        row[runs.id].toString(), row[runs.mapName], category, row[runs.playerSteamid],
        row[players.lastNickname], row[runs.timeMs], row[runs.checkpoints], row[runs.gochecks],
        row[runs.replayR2Key] != null, submittedAt,
    )
}
