package kz.global.api.api

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.websocket.DefaultWebSocketSession
import io.mockk.mockk
import kz.global.api.db.tables.GameServersTable
import kz.global.api.support.TestDatabase
import kz.global.api.support.adminAuth
import kz.global.api.support.setupAdminRoutes
import kz.global.api.ws.ConnectedPlayer
import kz.global.api.ws.GameServerSession
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import kotlin.test.*

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServersRouteTest {

    @BeforeAll
    fun setupClass() {
        TestDatabase.connect()
    }

    @BeforeEach
    fun clean() {
        TestDatabase.truncateAll()
    }

    @Test
    fun `online browser requires admin auth`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/servers/online")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `online browser exposes only the game endpoint and live details of eligible servers`() = testApplication {
        val ids = transaction {
            (0..5).map { index ->
                GameServersTable.insert {
                    it[name] = "Server $index"
                    it[accessKey] = ByteArray(16) { index.toByte() }
                    it[gameAddress] = if (index == 2) null else "kz.example.org:${27015 + index}"
                    it[allowedIps] = "192.0.2.77"
                    it[active] = index != 3
                }[GameServersTable.id]
            }
        }
        setupAdminRoutes(configureRegistry = {
            kotlinx.coroutines.runBlocking {
                ids.dropLast(1).forEachIndexed { index, id ->
                    val session = GameServerSession(id, mockk(relaxed = true))
                    session.currentMap = "kz_canyon"
                    if (index != 4) session.pluginVersionId = 1
                    if (index == 0) session.addPlayer(ConnectedPlayer("STEAM_0:1:42", "Player"))
                    register(session)
                }
            }
        })

        val response = client.get("/admin/servers/online") { header(HttpHeaders.Authorization, adminAuth()) }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val servers = Json.parseToJsonElement(response.bodyAsText()).jsonArray.map { it.jsonObject }
        assertEquals(setOf(ids[0], ids[1]), servers.map { it.getValue("id").jsonPrimitive.int }.toSet())
        val first = servers.single { it.getValue("id").jsonPrimitive.int == ids[0] }
        assertEquals(setOf("id", "name", "gameAddress", "currentMap", "playerCount"), first.keys)
        assertEquals("kz.example.org:27015", first.getValue("gameAddress").jsonPrimitive.content)
        assertEquals("kz_canyon", first.getValue("currentMap").jsonPrimitive.content)
        assertEquals(listOf(0, 1), servers.map { it.getValue("playerCount").jsonPrimitive.int }.sorted())
    }

    @Test
    fun `managers can set change and remove the join address independently of allowed IPs`() = testApplication {
        setupAdminRoutes()
        val created = client.post("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"name":"EU","allowed_ips":"192.0.2.7","game_address":"192.0.2.8:27015"}""")
        }
        val id = Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.int
        suspend fun patch(body: String) = client.patch("/admin/servers/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status
        suspend fun address(): String? {
            val list = client.get("/admin/servers") { header(HttpHeaders.Authorization, adminAuth()) }
            return Json.parseToJsonElement(list.bodyAsText()).jsonArray.single().jsonObject["gameAddress"]
                ?.jsonPrimitive?.contentOrNull
        }

        val ipUpdate = patch("""{"allowed_ips":"192.0.2.9"}""")
        val original = address()
        val update = patch("""{"game_address":"kz.example.org:27016"}""")
        val changed = address()
        val clear = patch("""{"game_address":""}""")

        assertEquals(HttpStatusCode.NoContent, ipUpdate)
        assertEquals("192.0.2.8:27015", original)
        assertEquals(HttpStatusCode.NoContent, update)
        assertEquals("kz.example.org:27016", changed)
        assertEquals(HttpStatusCode.NoContent, clear)
        assertNull(address())
        assertEquals("192.0.2.9", transaction { GameServersTable.selectAll().single()[GameServersTable.allowedIps] })
    }

    @Test
    fun `invalid game addresses cannot create registrations or replace a stored address`() = testApplication {
        setupAdminRoutes()
        val id = transaction {
            GameServersTable.insert {
                it[name] = "EU"
                it[accessKey] = ByteArray(16)
                it[gameAddress] = "192.0.2.1:27015"
            }[GameServersTable.id]
        }

        val create = client.post("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"name":"other","game_address":"host:0"}""")
        }
        val patches = listOf("host", "a:65536", "user@host:27015", "host:80/path", "host:80?x", "steam://x:1").map {
            client.patch("/admin/servers/$id") {
                header(HttpHeaders.Authorization, adminAuth())
                contentType(ContentType.Application.Json)
                setBody("""{"game_address":"$it"}""")
            }.status
        }

        assertEquals(HttpStatusCode.BadRequest, create.status)
        assertTrue(patches.all { it == HttpStatusCode.BadRequest })
        assertEquals("192.0.2.1:27015", transaction { GameServersTable.selectAll().single()[GameServersTable.gameAddress] })
    }

    // ─── Authentication ───────────────────────────────────────────────────────

    @Test
    fun `GET servers requires admin auth`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/servers")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `GET servers rejects wrong bearer key`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/servers") {
            header(HttpHeaders.Authorization, "Bearer wrong-key")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    // ─── GET /admin/servers ───────────────────────────────────────────────────

    @Test
    fun `GET servers returns empty list when no servers exist`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(0, Json.parseToJsonElement(response.bodyAsText()).jsonArray.size)
    }

    @Test
    fun `GET servers returns existing servers`() = testApplication {
        setupAdminRoutes()
        transaction {
            GameServersTable.insert {
                it[name] = "server-a"
                it[accessKey] = ByteArray(16)
            }
            GameServersTable.insert {
                it[name] = "server-b"
                it[accessKey] = ByteArray(16) { 1 }
            }
        }

        val response = client.get("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonArray
        assertEquals(2, body.size)
        assertEquals(setOf("server-a", "server-b"), body.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())
    }

    // ─── POST /admin/servers ──────────────────────────────────────────────────

    @Test
    fun `POST servers creates a server and returns 32-char access key`() = testApplication {
        setupAdminRoutes()

        val response = client.post("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"name":"new-server"}""")
        }

        assertEquals(HttpStatusCode.Created, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("new-server", body["name"]!!.jsonPrimitive.content)
        assertEquals(32, body["accessKey"]!!.jsonPrimitive.content.length, "Access key should be 16 bytes = 32 hex chars")
    }

    @Test
    fun `POST servers persists the server in the database`() = testApplication {
        setupAdminRoutes()

        client.post("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"name":"persist-check"}""")
        }

        val count = transaction {
            GameServersTable.selectAll()
                .where { GameServersTable.name eq "persist-check" }
                .count()
        }
        assertEquals(1L, count)
    }

    // ─── PATCH /admin/servers/{id} ────────────────────────────────────────────

    @Test
    fun `PATCH server updates allowed_ips`() = testApplication {
        setupAdminRoutes()
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "ip-patch"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
        }

        val response = client.patch("/admin/servers/$serverId") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"allowed_ips":"203.0.113.10,203.0.113.11"}""")
        }

        assertEquals(HttpStatusCode.NoContent, response.status)

        val allowedIps = transaction {
            GameServersTable.selectAll()
                .where { GameServersTable.id eq serverId }
                .single()[GameServersTable.allowedIps]
        }
        assertEquals("203.0.113.10,203.0.113.11", allowedIps)
    }

    @Test
    fun `PATCH server with non-numeric id returns 400`() = testApplication {
        setupAdminRoutes()

        val response = client.patch("/admin/servers/not-an-id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"allowed_ips":"203.0.113.10"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `PATCH server without allowed_ips returns 400`() = testApplication {
        setupAdminRoutes()
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "ip-patch-missing"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
        }

        val response = client.patch("/admin/servers/$serverId") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("{}")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `PATCH server requires admin auth`() = testApplication {
        setupAdminRoutes()
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "ip-patch-auth"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
        }

        val response = client.patch("/admin/servers/$serverId") {
            contentType(ContentType.Application.Json)
            setBody("""{"allowed_ips":"203.0.113.10"}""")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    // ─── DELETE /admin/servers/{id} ───────────────────────────────────────────

    @Test
    fun `deleting an unallocated id allows the next server to connect`() = testApplication {
        val registry = kz.global.api.ws.ConnectedServersRegistry()
        setupAdminRoutes(registry = registry)
        val nextId = transaction {
            GameServersTable.insert {
                it[name] = "previous"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id] + 1
        }

        val deleted = client.delete("/admin/servers/$nextId") { header(HttpHeaders.Authorization, adminAuth()) }
        val created = client.post("/admin/servers") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"name":"new-server"}""")
        }
        val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        val authenticated = kz.global.api.auth.resolveGameServerToken(body.getValue("accessKey").jsonPrimitive.content, "127.0.0.1")

        assertEquals(HttpStatusCode.NotFound, deleted.status)
        assertEquals(nextId, authenticated)
        assertTrue(registry.register(kz.global.api.support.mockSession(nextId).first))
        val events = kz.global.api.db.tables.EventLogTable
        assertEquals(0L, transaction { events.selectAll().where { events.eventType eq "SERVER_DEACTIVATED" }.count() })
    }

    @Test
    fun `DELETE server deactivates and disconnects an existing server idempotently`() = testApplication {
        val registry = kz.global.api.ws.ConnectedServersRegistry()
        setupAdminRoutes(registry = registry)
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "to-delete"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
        }

        startApplication()
        assertTrue(registry.register(kz.global.api.support.mockSession(serverId).first))

        val response = client.delete("/admin/servers/$serverId") { header(HttpHeaders.Authorization, adminAuth()) }
        val repeated = client.delete("/admin/servers/$serverId") { header(HttpHeaders.Authorization, adminAuth()) }

        assertNull(registry.get(serverId))
        assertEquals(HttpStatusCode.NoContent, repeated.status)
        assertEquals(HttpStatusCode.NoContent, response.status)
        val active = transaction {
            GameServersTable.selectAll()
                .where { GameServersTable.id eq serverId }
                .single()[GameServersTable.active]
        }
        assertFalse(active)
    }

    @Test
    fun `DELETE server with non-numeric id returns 400`() = testApplication {
        setupAdminRoutes()

        val response = client.delete("/admin/servers/abc") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // ─── GET /admin/servers/connected ─────────────────────────────────────────

    @Test
    fun `GET connected returns empty list when no sessions active`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/servers/connected") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(0, Json.parseToJsonElement(response.bodyAsText()).jsonArray.size)
    }

    @Test
    fun `GET connected serializes active sessions`() = testApplication {
        setupAdminRoutes(configureRegistry = {
            val socket = mockk<DefaultWebSocketSession>(relaxed = true)
            kotlinx.coroutines.runBlocking {
                register(GameServerSession(3, socket).also { it.currentMap = "bkz_goldbhop" })
            }
        })

        val response = client.get("/admin/servers/connected") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val sessions = Json.parseToJsonElement(response.bodyAsText()).jsonArray
        assertEquals(1, sessions.size)
        assertEquals(3, sessions[0].jsonObject["server_id"]!!.jsonPrimitive.int)
        assertEquals("bkz_goldbhop", sessions[0].jsonObject["current_map"]!!.jsonPrimitive.content)
    }
}
