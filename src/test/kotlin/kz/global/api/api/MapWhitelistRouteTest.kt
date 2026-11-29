package kz.global.api.api

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import kz.global.api.db.tables.EventLogTable
import kz.global.api.support.TestDatabase
import kz.global.api.support.adminAuth
import kz.global.api.support.setupAdminRoutes
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import kotlin.test.*

class MapWhitelistRouteTest {
    @BeforeEach
    fun reset() {
        TestDatabase.connect()
        TestDatabase.truncateAll()
    }

    @Test
    fun `approving a BSP adds an empty public leaderboard and revocation archives it`() = testApplication {
        setupAdminRoutes()
        val route = "/admin/map-whitelist/kz_stage"
        val body = """{"sha256":"${"a".repeat(64)}","crc32":4294967295}"""
        suspend fun approve() = client.put(route) {
            header(HttpHeaders.Authorization, adminAuth())
            header("X-Admin-Actor", "operator")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val unauthorized = client.get("/admin/map-whitelist")
        val missing = client.get("/v1/maps/kz_stage/leaderboard")
        val first = approve()
        val duplicate = approve()
        val leaderboard = client.get("/v1/maps/kz_stage/leaderboard")
        val removed = client.delete(route) { header(HttpHeaders.Authorization, adminAuth()) }
        val archived = client.get("/admin/map-whitelist") { header(HttpHeaders.Authorization, adminAuth()) }

        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(HttpStatusCode.NoContent, first.status)
        assertEquals(HttpStatusCode.NoContent, duplicate.status)
        assertEquals(HttpStatusCode.OK, leaderboard.status)
        assertTrue(Json.parseToJsonElement(leaderboard.bodyAsText()).jsonObject.getValue("items").jsonArray.isEmpty())
        assertEquals(HttpStatusCode.NoContent, removed.status)
        assertFalse(Json.parseToJsonElement(archived.bodyAsText()).jsonArray.single()
            .jsonObject.getValue("active").jsonPrimitive.boolean)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/maps/kz_stage/leaderboard").status)
        val events = transaction { EventLogTable.selectAll().map { it[EventLogTable.payload] } }
        assertEquals(2, events.size)
        assertTrue(events.any { Json.parseToJsonElement(it).jsonObject["actor"]?.jsonPrimitive?.content == "operator" })
    }
}
