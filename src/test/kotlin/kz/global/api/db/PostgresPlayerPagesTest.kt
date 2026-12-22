package kz.global.api.db

import kotlinx.coroutines.runBlocking
import kz.global.api.domain.rankings.PlayerPageRequest
import kz.global.api.domain.rankings.PublicRankings
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

@Tag("postgres")
class PostgresPlayerPagesTest {
    @Test
    fun `directory and personal bests page through a populated leaderboard within the public query timeout`() {
        val url = checkNotNull(System.getenv("KZ_TEST_POSTGRES_URL"))
        val user = checkNotNull(System.getenv("KZ_TEST_POSTGRES_USER"))
        val password = checkNotNull(System.getenv("KZ_TEST_POSTGRES_PASSWORD"))
        val schema = "players_${Uuid.random().toHexString()}"
        val flyway = Flyway.configure().dataSource(url, user, password).defaultSchema(schema).cleanDisabled(false).load()
        try {
            flyway.migrate()
            val db = Database.connect(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema",
                "org.postgresql.Driver", user, password)
            transaction(db) {
                exec("INSERT INTO game_server (name, access_key) VALUES ('test', decode('01','hex'))")
                exec("INSERT INTO plugin_version (semver, checksum_linux, checksum_windows) VALUES ('test', decode('01','hex'), decode('02','hex'))")
                exec("INSERT INTO player (steamid, last_nickname) SELECT 'STEAM_0:0:' || i, 'Runner_' || i FROM generate_series(1,2000) i")
                exec("INSERT INTO map (name) SELECT 'kz_' || i FROM generate_series(1,25) i")
                exec("""
                    INSERT INTO map_record (id, server_id, player_steamid, map_name, time_ms, checkpoints, gochecks, local_uid, plugin_version_id)
                    SELECT gen_random_uuid(), 1, steamid, name, 10000 + attempt, 0, 0, steamid || name || attempt, 1
                    FROM player CROSS JOIN map CROSS JOIN generate_series(1,2) attempt
                """.trimIndent())
                exec("INSERT INTO best_pro_record SELECT player_steamid, map_name, id FROM map_record WHERE time_ms = 10001")
                exec("INSERT INTO global_best_time SELECT map_name, 'pro', record_id FROM best_pro_record WHERE player_steamid = 'STEAM_0:0:1'")
                exec("ANALYZE map_record")
                exec("ANALYZE best_pro_record")
                exec("ANALYZE player")
            }
            val rankings = PublicRankings()

            val directory = runBlocking { rankings.playerDirectory(PlayerPageRequest(80, 25, null, "-last_seen")) }
            val leaders = runBlocking { rankings.playerDirectory(PlayerPageRequest(1, 25, "RUNNER_", "-global_best_times")) }
            val bests = runBlocking { rankings.personalBestPage("STEAM_0:0:1", "pro", PlayerPageRequest(2, 10, "kz_", "time")) }

            assertEquals(2000L, directory.totalCount)
            assertEquals(25, directory.items.size)
            assertEquals(25L, leaders.items.first().globalBestTimes.pro)
            assertEquals(50L, leaders.items.first().runs.pro)
            assertEquals(leaders.items.first(), bests.player)
            assertEquals(25L, bests.totalCount)
            assertEquals(10, bests.items.size)
        } finally {
            flyway.clean()
        }
    }
}
