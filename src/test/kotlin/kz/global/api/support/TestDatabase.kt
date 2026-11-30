package kz.global.api.support

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Shared in-memory H2 URL (PostgreSQL compatibility mode).
 * Must match `database.url` in `application-test.conf` so full [kz.global.api.module] tests share the same DB as [TestDatabase].
 */
const val TEST_JDBC_URL =
    "jdbc:h2:mem:kz_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;" +
        "DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DEFAULT_NULL_ORDERING=HIGH"

object TestDatabase {

    val database: Database by lazy {
        val migrations = Flyway.configure()
            .dataSource(TEST_JDBC_URL, "sa", "")
            .locations("classpath:db/migration")
        migrations.target("8").load().migrate()
        val database = Database.connect(url = TEST_JDBC_URL, driver = "org.h2.Driver", user = "sa", password = "")

        // H2 assigns a different name to the original unnamed UNIQUE constraint.
        // Normalize it to PostgreSQL's name before applying V9 in the test database.
        transaction(database) {
            val legacyConstraint = checkNotNull(exec("""
                SELECT constraints.constraint_name
                FROM information_schema.table_constraints constraints
                JOIN information_schema.key_column_usage columns
                  USING (constraint_catalog, constraint_schema, constraint_name)
                WHERE constraints.table_schema = CURRENT_SCHEMA
                  AND constraints.table_name = 'map_record'
                  AND constraints.constraint_type = 'UNIQUE'
                  AND columns.column_name = 'local_uid'
            """.trimIndent()) { rows ->
                check(rows.next())
                val name = rows.getString(1)
                check(!rows.next())
                name
            })
            check(legacyConstraint.matches(Regex("[A-Za-z0-9_]+")))
            exec("""ALTER TABLE map_record RENAME CONSTRAINT "$legacyConstraint" TO map_record_local_uid_key""")
        }
        migrations.target(MigrationVersion.LATEST).load().migrate()
        database
    }

    /** Force lazy initialization — call once in @BeforeAll. */
    fun connect() { database }

    /**
     * Wipes all application tables between tests in FK-safe dependency order.
     * Uses DELETE FROM (compatible with both H2 and PostgreSQL).
     */
    fun truncateAll() {
        transaction(database) {
            listOf(
                "world_record", "best_nub_record", "best_pro_record",
                "replay_upload_attempt", "map_record", "map_minimum_time", "replay_upload_session",
                "event_log", "plugin_version", "game_server", "player", "map",
            ).forEach { table -> exec("DELETE FROM $table") }
        }
    }
}
