package kz.global.api.domain.rankings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kz.global.api.db.tables.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction

@Serializable
data class RankedMap(val name: String)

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
)

class PublicRankings {
    private val wr = WorldRecordsTable
    private val runs = MapRecordsTable
    private val players = PlayersTable

    private suspend fun <T> read(block: () -> T): T = withContext(Dispatchers.IO) {
        suspendTransaction {
            queryTimeout = 2
            maxAttempts = 1
            block()
        }
    }

    private fun eligibleWorldRecords() = (wr innerJoin runs)
        .select(wr.mapName)
        .where { runs.leaderboardEligible() }

    suspend fun maps(after: String?, count: Int): List<RankedMap> = read {
        eligibleWorldRecords().withDistinct()
            .apply { if (after != null) andWhere { wr.mapName greater after } }
            .orderBy(wr.mapName).limit(count).map { RankedMap(it[wr.mapName]) }
    }

    suspend fun worldRecords(category: String?, after: List<String>, count: Int): List<RankedRun> = read {
        (wr innerJoin runs innerJoin players).select(runFields() + wr.category)
            .where { runs.leaderboardEligible() }
            .apply {
                if (category != null) andWhere { wr.category eq category }
                if (after.isNotEmpty()) andWhere {
                    (wr.mapName greater after[0]) or ((wr.mapName eq after[0]) and (wr.category greater after[1]))
                }
            }
            .orderBy(wr.mapName to SortOrder.ASC, wr.category to SortOrder.ASC)
            .limit(count).map { run(it, it[wr.category]) }
    }

    suspend fun leaderboard(map: String, category: String, after: List<String>, count: Int): List<RankedRun>? = read {
        if (eligibleWorldRecords().andWhere { wr.mapName eq map }.limit(1).empty()) return@read null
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
        (wr innerJoin runs).select(runs.replayR2Key)
            .where { (wr.mapName eq map) and (wr.category eq category) and runs.leaderboardEligible() }
            .singleOrNull()?.get(runs.replayR2Key)
    }

    private fun runFields() = listOf(runs.id, runs.mapName, runs.playerSteamid, players.lastNickname,
        runs.timeMs, runs.checkpoints, runs.gochecks)

    private fun run(row: ResultRow, category: String) = RankedRun(
        row[runs.id].toString(), row[runs.mapName], category, row[runs.playerSteamid],
        row[players.lastNickname], row[runs.timeMs], row[runs.checkpoints], row[runs.gochecks],
    )
}
