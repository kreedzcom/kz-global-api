package kz.global.api.domain.rankings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kz.global.api.db.tables.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*

@Serializable
internal data class PlayerStats(
    val steamid: String,
    val nickname: String,
    @SerialName("last_seen_at") val lastSeenAt: String,
    @SerialName("first_seen_at") val firstSeenAt: String,
    @SerialName("last_run_at") val lastRunAt: String,
    val maps: Long,
    @SerialName("personal_bests") val personalBests: CategoryCounts,
    @SerialName("global_best_times") val globalBestTimes: CategoryCounts,
    val runs: CategoryCounts,
)

@Serializable
internal data class CategoryCounts(val pro: Long, val nub: Long)

@Serializable
internal data class PlayerPage<T>(
    val items: List<T>,
    val page: Int,
    @SerialName("total_count") val totalCount: Long,
    @SerialName("total_pages") val totalPages: Long,
    val player: PlayerStats? = null,
) {
    fun nextPage() = if (page < totalPages) (page + 1L).toString() else null
}

internal data class PlayerPageRequest(val page: Int, val limit: Int, val search: String?, val sort: String) {
    val column = sort.removePrefix("-")
    val direction = if (sort.startsWith("-")) SortOrder.DESC else SortOrder.ASC
    val offset = (page - 1L) * limit
    val pattern = search?.lowercase()?.let {
        "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    }

    fun <T> result(items: List<T>, total: Long, player: PlayerStats? = null) =
        PlayerPage(items, page, total, (total + limit - 1) / limit, player)
}

// Each eligible run can hold at most one PB and one global best time. Join by record ID,
// so superseded runs still contribute to activity but never inflate the best counts.
internal object PlayerPages {
    private val players = PlayersTable
    private val runs = MapRecordsTable
    private val pro = BestProRecordsTable
    private val nub = BestNubRecordsTable
    private val globalBests = GlobalBestTimesTable
    private val proCount = pro.recordId.count()
    private val nubCount = nub.recordId.count()
    private val bestCount = proCount + nubCount
    private val mapCount = Count(Coalesce(pro.mapName, nub.mapName), distinct = true)
    private val globalBestCount = globalBests.recordId.count()
    private val runCount = runs.id.count()
    private val proRuns = case().When(runs.gochecks eq 0, longLiteral(1)).Else(longLiteral(0)).sum()
    private val proGlobalBests = case().When(globalBests.category eq "pro", longLiteral(1)).Else(longLiteral(0)).sum()
    private val latest = runs.createdAt.max()
    private val seen = CustomFunction("GREATEST", players.lastSeenAt.columnType, players.lastSeenAt, latest)
    private val identity = listOf(players.steamid, players.lastNickname, players.firstSeenAt, players.lastSeenAt)

    private fun summaries() = (players innerJoin runs)
        .join(pro, JoinType.LEFT, runs.id, pro.recordId)
        .join(nub, JoinType.LEFT, runs.id, nub.recordId)
        .join(globalBests, JoinType.LEFT, runs.id, globalBests.recordId)
        .select(identity + listOf(proCount, nubCount, mapCount, globalBestCount, runCount, proRuns, proGlobalBests, latest, seen))
        .where { runs.leaderboardEligible() }
        .groupBy(*identity.toTypedArray())
        .having { bestCount greater 0L }

    private fun stats(row: ResultRow): PlayerStats {
        val proGlobalBest = requireNotNull(row[proGlobalBests])
        val proTotal = requireNotNull(row[proRuns])
        return PlayerStats(
            row[players.steamid], row[players.lastNickname], row[seen].toString(),
            row[players.firstSeenAt].toString(), requireNotNull(row[latest]).toString(), row[mapCount],
            CategoryCounts(row[proCount], row[nubCount]),
            CategoryCounts(proGlobalBest, row[globalBestCount] - proGlobalBest),
            CategoryCounts(proTotal, row[runCount] - proTotal),
        )
    }

    fun directory(request: PlayerPageRequest, ranked: Query): PlayerPage<PlayerStats> {
        request.pattern?.let { pattern ->
            val matches = (players.lastNickname.lowerCase() like pattern) or (players.steamid.lowerCase() like pattern)
            ranked.andWhere { matches }
        }
        val total = ranked.count()
        if (request.offset >= total) return request.result(emptyList(), total)

        // Sort by just the requested metric, then calculate the full breakdown in one page-sized batch.
        val key = orderKey(request.column, ranked)
        val ids = ranked
            .orderBy(key to request.direction, players.steamid to SortOrder.ASC)
            .limit(request.limit).offset(request.offset).map { it[players.steamid] }
        val rows = summaries().andWhere { players.steamid inList ids }.map(::stats).associateBy { it.steamid }
        return request.result(ids.mapNotNull(rows::get), total)
    }

    private fun orderKey(column: String, ranked: Query): Expression<*> {
        if (column == "nickname") return players.lastNickname.lowerCase()
        if (column == "last_seen") {
            val lastRun = latest.alias("last_run")
            val activity = runs.select(runs.playerSteamid, lastRun).where { runs.leaderboardEligible() }
                .groupBy(runs.playerSteamid).alias("activity")
            ranked.adjustColumnSet { join(activity, JoinType.INNER, players.steamid, activity[runs.playerSteamid]) }
            return CustomFunction("GREATEST", players.lastSeenAt.columnType, players.lastSeenAt, activity[lastRun])
        }
        val measure = when (column) {
            "global_best_times" -> globalBestCount
            "maps" -> mapCount
            else -> bestCount
        }.alias("total")
        val source = if (column == "global_best_times") globalBests innerJoin runs else
            runs.join(pro, JoinType.LEFT, runs.id, pro.recordId).join(nub, JoinType.LEFT, runs.id, nub.recordId)
        val totals = source.select(runs.playerSteamid, measure).where { runs.leaderboardEligible() }
            .groupBy(runs.playerSteamid).alias("totals")
        ranked.adjustColumnSet { join(totals, JoinType.LEFT, players.steamid, totals[runs.playerSteamid]) }
        return Coalesce(totals[measure], longLiteral(0))
    }

    fun summary(steamid: String): PlayerStats? = summaries()
        .andWhere { players.steamid eq steamid }.singleOrNull()?.let(::stats)
}
