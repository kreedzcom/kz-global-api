package kz.global.api.api

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kz.global.api.support.adminAuth
import kz.global.api.support.setupAdminRoutes
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

@Tag("postgres")
class PostgresPluginVersionTest {
    @Test
    fun `concurrent overlapping publications admit a single registration`() = testApplication {
        val url = requireNotNull(System.getenv("KZ_TEST_POSTGRES_URL"))
        val user = requireNotNull(System.getenv("KZ_TEST_POSTGRES_USER"))
        val password = requireNotNull(System.getenv("KZ_TEST_POSTGRES_PASSWORD"))
        Flyway.configure().dataSource(url, user, password).load().migrate()
        Database.connect(url, "org.postgresql.Driver", user, password)
        setupAdminRoutes()
        startApplication()
        val version = "test-${Uuid.random()}"
        val a = "a".repeat(32)
        val b = "b".repeat(32)
        val c = "c".repeat(32)
        val statuses = coroutineScope {
            listOf(a to b, c to a).map { (linux, windows) ->
                async(Dispatchers.IO) {
                    client.post("/admin/plugin-versions") {
                        header(HttpHeaders.Authorization, adminAuth())
                        contentType(ContentType.Application.Json)
                        setBody("""{"semver":"$version","checksum_linux":"$linux","checksum_windows":"$windows"}""")
                    }.status.value
                }
            }.awaitAll()
        }
        assertEquals(listOf(201, 409), statuses.sorted())
    }
}
