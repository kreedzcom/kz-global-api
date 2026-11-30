package kz.global.api.domain.replays

import kotlin.test.Test
import kotlin.uuid.Uuid
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Tag

@Tag("postgres")
class PostgresReplayRecoveryTest {
    @Test
    fun `replay policy holds on PostgreSQL`() {
        val url = requireNotNull(System.getenv("KZ_TEST_POSTGRES_URL"))
        val user = requireNotNull(System.getenv("KZ_TEST_POSTGRES_USER"))
        val password = requireNotNull(System.getenv("KZ_TEST_POSTGRES_PASSWORD"))
        val schema = "replay_${Uuid.random().toHexString()}"
        val flyway = Flyway.configure().dataSource(url, user, password).defaultSchema(schema).cleanDisabled(false).load()
        try {
            flyway.migrate()
            val schemaUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
            Database.connect(schemaUrl, "org.postgresql.Driver", user, password)
            val fixture = ReplayServiceDbTest()
            fixture.seedReplayServices()
            fixture.`cleanup retries abandoned uploads and preserves the committed replay`()
            fixture.`cleanup claims fence attachment and preserve committed evidence`()
        } finally {
            flyway.clean()
        }
    }
}
