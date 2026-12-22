package kz.global.api.db

import kz.global.api.db.tables.MapRecordsTable
import kz.global.api.db.tables.GameServersTable
import kz.global.api.db.tables.GlobalBestTimesTable
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@Tag("postgres")
class PostgresMigrationTest {

    @Test
    fun `adding game addresses preserves existing registrations and access restrictions`() {
        val url = checkNotNull(System.getenv("KZ_TEST_POSTGRES_URL"))
        val user = checkNotNull(System.getenv("KZ_TEST_POSTGRES_USER"))
        val password = checkNotNull(System.getenv("KZ_TEST_POSTGRES_PASSWORD"))
        val schema = "server_browser_${Uuid.random().toHexString()}"
        val schemaUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
        val database = Database.connect(schemaUrl, "org.postgresql.Driver", user, password)
        val flyway = Flyway.configure().dataSource(url, user, password).defaultSchema(schema)
            .cleanDisabled(false).load()
        try {
            val previous = flyway.info().pending().mapNotNull { it.version }
                .last { it < MigrationVersion.fromVersion("14") }
            Flyway.configure().dataSource(url, user, password).defaultSchema(schema)
                .target(previous).load().migrate()
            transaction(database) {
                exec("""
                    INSERT INTO game_server (name, access_key, allowed_ips)
                    VALUES ('EU', decode('00112233445566778899aabbccddeeff', 'hex'), '192.0.2.1')
                """.trimIndent())
            }

            flyway.migrate()

            transaction(database) {
                val old = GameServersTable.selectAll().single()
                assertEquals(null, old[GameServersTable.gameAddress])
                GameServersTable.update { it[gameAddress] = "kz.example.org:27015" }
                val updated = GameServersTable.selectAll().single()
                assertEquals("kz.example.org:27015", updated[GameServersTable.gameAddress])
                assertEquals("192.0.2.1", updated[GameServersTable.allowedIps])
                assertTrue(updated[GameServersTable.accessKey].contentEquals(old[GameServersTable.accessKey]))
            }
        } finally {
            flyway.clean()
        }
    }

    @Test
    fun `public ranking indexes exist on fresh and upgraded schemas`() {
        val url = checkNotNull(System.getenv("KZ_TEST_POSTGRES_URL"))
        val user = checkNotNull(System.getenv("KZ_TEST_POSTGRES_USER"))
        val password = checkNotNull(System.getenv("KZ_TEST_POSTGRES_PASSWORD"))

        for (previous in listOf(null, "10", "11", "12")) {
            val schema = "replays_${Uuid.random().toHexString()}"
            val schemaUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
            val flyway = Flyway.configure().dataSource(url, user, password).defaultSchema(schema)
                .cleanDisabled(false).load()
            try {
                if (previous != null) {
                    Flyway.configure().dataSource(url, user, password).defaultSchema(schema)
                        .target(previous).load().migrate()
                }

                flyway.migrate()
                val database = Database.connect(schemaUrl, "org.postgresql.Driver", user, password)

                assertEquals("14", flyway.info().current().version.version)
                transaction(database) {
                    exec("SELECT indexname FROM pg_indexes WHERE schemaname = current_schema()") { rows ->
                        val indexes = buildSet { while (rows.next()) add(rows.getString(1)) }
                        assertTrue("idx_map_record_recent_replays" in indexes)
                        assertTrue("idx_map_record_recent_replays_by_map" in indexes)
                        assertTrue("idx_global_best_time_category_map" in indexes)
                        assertTrue("idx_global_best_time_record_id" in indexes)
                        assertTrue("global_best_time_pkey" in indexes)
                        assertTrue(indexes.none { "world_record" in it })
                        assertTrue("idx_player_nickname" in indexes)
                        assertTrue("idx_map_record_checkpoints" in indexes)
                        assertTrue("idx_map_record_gochecks" in indexes)
                    }
                }
            } finally {
                flyway.clean()
            }
        }
    }

    @Test
    fun `upgrade from the original V2 keeps records and allows the same uid on another server`() {
        val url = checkNotNull(System.getenv("KZ_TEST_POSTGRES_URL"))
        val user = checkNotNull(System.getenv("KZ_TEST_POSTGRES_USER"))
        val password = checkNotNull(System.getenv("KZ_TEST_POSTGRES_PASSWORD"))
        val schema = "upgrade_${Uuid.random().toHexString()}"
        val schemaUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
        val database = Database.connect(schemaUrl, "org.postgresql.Driver", user, password)
        val flyway = Flyway.configure().dataSource(url, user, password).defaultSchema(schema)
            .cleanDisabled(false).load()
        val recordId = Uuid.random()
        val replayKey = "replays/$recordId.krpz"
        try {
            val previousRelease = Flyway.configure().dataSource(url, user, password).defaultSchema(schema)
                .target("5").load()
            previousRelease.migrate()
            val v2 = previousRelease.info().applied().single { it.version?.version == "2" }
            assertEquals(1123810387, v2.checksum)
            transaction(database) {
                exec("""
                    INSERT INTO game_server (id, name, access_key)
                    VALUES (1, 'first', decode('01', 'hex')), (2, 'second', decode('02', 'hex'))
                """.trimIndent())
                exec("""
                    INSERT INTO plugin_version (id, semver, checksum_linux, checksum_windows)
                    VALUES (1, '1.0.0', decode('01', 'hex'), decode('01', 'hex'))
                """.trimIndent())
                exec("INSERT INTO player (steamid, last_nickname) VALUES ('STEAM_0:0:11', 'Player')")
                exec("INSERT INTO map (name) VALUES ('kz_upgrade')")
                exec("""
                    INSERT INTO map_record
                        (id, server_id, player_steamid, map_name, time_ms, checkpoints, gochecks, local_uid, replay_r2_key, plugin_version_id)
                    VALUES (?, 1, 'STEAM_0:0:11', 'kz_upgrade', 20000, 0, 0, 'shared', ?, 1)
                """.trimIndent(), listOf(MapRecordsTable.id.columnType to recordId, MapRecordsTable.replayR2Key.columnType to replayKey))
                exec(
                    "INSERT INTO world_record (map_name, category, record_id) VALUES ('kz_upgrade', 'pro', ?)",
                    listOf(GlobalBestTimesTable.recordId.columnType to recordId),
                )
            }

            Flyway.configure().dataSource(url, user, password).defaultSchema(schema).target("9").load().migrate()
            Flyway.configure().dataSource(url, user, password).defaultSchema(schema).target("12").load().migrate()
            flyway.migrate()
            transaction(database) {
                exec("""
                    INSERT INTO map_record
                        (id, server_id, player_steamid, map_name, time_ms, checkpoints, gochecks, local_uid, plugin_version_id)
                    VALUES (?, 2, 'STEAM_0:0:11', 'kz_upgrade', 25000, 0, 0, 'shared', 1)
                """.trimIndent(), listOf(MapRecordsTable.id.columnType to Uuid.random()))
            }

            transaction(database) {
                val records = MapRecordsTable.selectAll().where { MapRecordsTable.localUid eq "shared" }.toList()
                assertEquals(setOf(1, 2), records.map { it[MapRecordsTable.serverId] }.toSet())
                assertEquals(null, records.single { it[MapRecordsTable.id] == recordId }[MapRecordsTable.communityName])
                assertEquals(replayKey, records.single { it[MapRecordsTable.id] == recordId }[MapRecordsTable.replayR2Key])
                assertEquals(recordId, GlobalBestTimesTable.selectAll().single()[GlobalBestTimesTable.recordId])
            }
        } finally {
            flyway.clean()
        }
    }
}
