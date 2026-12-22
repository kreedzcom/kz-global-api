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

        // V9 and V13 reference PostgreSQL's generated names for unnamed V2 constraints.
        // H2 generates unrelated names, so match them by table, type and column first.
        transaction(database) {
            val constraints: Map<Pair<String, String>, String> = checkNotNull(exec("""
                SELECT constraints.table_name, constraints.constraint_name,
                       constraints.constraint_type, columns.column_name
                FROM information_schema.table_constraints constraints
                LEFT JOIN information_schema.key_column_usage columns
                  USING (constraint_catalog, constraint_schema, constraint_name)
                WHERE constraints.table_schema = CURRENT_SCHEMA
                  AND (constraints.table_name = 'world_record'
                    OR (constraints.table_name = 'map_record' AND constraints.constraint_type = 'UNIQUE'
                        AND columns.column_name = 'local_uid'))
            """.trimIndent()) { rows ->
                buildMap<Pair<String, String>, String> {
                    while (rows.next()) {
                        val table = rows.getString(1)
                        val column = rows.getString(4)
                        val suffix = when (rows.getString(3)) {
                            "UNIQUE" -> "local_uid_key"
                            "PRIMARY KEY" -> "pkey"
                            "FOREIGN KEY" -> "${column}_fkey"
                            "CHECK" -> "category_check"
                            else -> continue
                        }
                        put(table to rows.getString(2), "${table}_$suffix")
                    }
                }
            })
            for ((source, target) in constraints) {
                val (table, name) = source
                check(name.matches(Regex("[A-Za-z0-9_]+")))
                exec("""ALTER TABLE $table RENAME CONSTRAINT "$name" TO $target""")
            }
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
                "global_best_time", "best_nub_record", "best_pro_record",
                "map_record", "map_minimum_time", "replay_upload_session",
                "event_log", "plugin_version", "game_server", "player", "map",
            ).forEach { table -> exec("DELETE FROM $table") }
        }
    }
}
