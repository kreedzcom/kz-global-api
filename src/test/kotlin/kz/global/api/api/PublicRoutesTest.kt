package kz.global.api.api

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kz.global.api.db.tables.*
import kz.global.api.storage.R2Client
import kz.global.api.support.TestDatabase
import kz.global.api.support.setupAdminRoutes
import kz.global.api.util.uuidV7
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

class PublicRoutesTest {
    private var server = 0
    private var version = 0

    @BeforeTest
    fun setup() {
        TestDatabase.connect()
        TestDatabase.truncateAll()
        transaction {
            server = GameServersTable.insert {
                it[name] = "test"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
            version = PluginVersionsTable.insert {
                it[semver] = "test"
                it[checksumLinux] = ByteArray(16)
                it[checksumWindows] = ByteArray(16)
            }[PluginVersionsTable.id]
        }
    }

    private fun seed(map: String, player: Int, category: String = "pro", wr: Boolean = true,
                     pending: Boolean = false): Uuid = transaction {
        val runId = uuidV7()
        val sid = "STEAM_0:0:$player"
        MapsTable.insertIgnore { it[name] = map }
        PlayersTable.insertIgnore { it[steamid] = sid; it[lastNickname] = "Player $player" }
        MapRecordsTable.insert {
            it[id] = runId
            it[serverId] = server
            it[playerSteamid] = sid
            it[mapName] = map
            it[timeMs] = 10_000
            it[checkpoints] = 0
            it[gochecks] = if (category == "pro") 0 else 1
            it[pluginVersionId] = version
            it[localUid] = runId.toString()
            it[replayR2Key] = "replays/$runId.krpz"
            it[leaderboardPending] = pending
        }
        if (category == "pro") BestProRecordsTable.insert {
            it[playerSteamid] = sid; it[mapName] = map; it[recordId] = runId
        } else BestNubRecordsTable.insert {
            it[playerSteamid] = sid; it[mapName] = map; it[recordId] = runId
        }
        if (wr) WorldRecordsTable.insert {
            it[mapName] = map
            it[WorldRecordsTable.category] = category
            it[recordId] = runId
        }
        runId
    }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `collections page eligible data with a stable tie break and scoped cursors`() = testApplication {
        setupAdminRoutes()
        seed("a", 2)
        seed("a", 1, wr = false)
        seed("a", 3, "nub")
        seed("b", 1)
        seed("private", 1, pending = true)

        val maps = client.get("/v1/maps").json()["items"]!!.jsonArray
        val first = client.get("/v1/maps/a/leaderboard?limit=1")
        val next = first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')
        val second = client.get(next).json()
        val cursor = first.json()["next_cursor"]!!.jsonPrimitive.content
        val wrongMap = client.get("/v1/maps/b/leaderboard?cursor=$cursor")
        val nub = client.get("/v1/world-records?category=nub").json()["items"]!!.jsonArray
        val wrPage = client.get("/v1/world-records?limit=1")
        val wrNext = client.get(wrPage.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>'))

        assertEquals(listOf("a", "b"), maps.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals("Player 1", first.json()["items"]!!.jsonArray.single().jsonObject["nickname"]!!.jsonPrimitive.content)
        assertEquals("Player 2", second["items"]!!.jsonArray.single().jsonObject["nickname"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, second["next_cursor"])
        assertEquals(HttpStatusCode.BadRequest, wrongMap.status)
        assertEquals("Player 3", nub.single().jsonObject["nickname"]!!.jsonPrimitive.content)
        assertEquals("pro", wrNext.json()["items"]!!.jsonArray.single().jsonObject["category"]!!.jsonPrimitive.content)
    }

    @Test
    fun `collections support cache validation HEAD and credential free CORS`() = testApplication {
        setupAdminRoutes()

        val first = client.get("/v1/maps")
        val etag = first.headers[HttpHeaders.ETag]
        val conditional = client.get("/v1/maps") { header(HttpHeaders.IfNoneMatch, "W/$etag") }
        val head = client.head("/v1/maps")
        val preflight = client.options("/v1/maps") { header(HttpHeaders.Origin, "https://example.org") }

        assertNotNull(etag)
        assertEquals(HttpStatusCode.NotModified, conditional.status)
        assertEquals("", conditional.bodyAsText())
        assertEquals(HttpStatusCode.OK, head.status)
        assertEquals(etag, head.headers[HttpHeaders.ETag])
        assertEquals("", head.bodyAsText())
        assertEquals(HttpStatusCode.NoContent, preflight.status)
        assertEquals("*", preflight.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNull(preflight.headers[HttpHeaders.AccessControlAllowCredentials])
    }

    @Test
    fun `invalid queries and methods produce public HTTP errors`() = testApplication {
        setupAdminRoutes()

        val invalid = listOf("limit=0", "limit=101", "limit=1&limit=2", "cursor=!!!", "unknown=1")
            .map { client.get("/v1/maps?$it") }
        val missing = client.get("/v1/maps/unknown/leaderboard")
        val write = client.post("/v1/maps")
        val badCategory = client.get("/v1/maps/a/replay?category=other")

        assertTrue(invalid.all { it.status == HttpStatusCode.BadRequest })
        assertTrue(invalid.all { it.contentType()?.withoutParameters().toString() == "application/problem+json" })
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(HttpStatusCode.MethodNotAllowed, write.status)
        assertEquals("GET, HEAD, OPTIONS", write.headers[HttpHeaders.Allow])
        assertEquals(HttpStatusCode.BadRequest, badCategory.status)
    }

    @Test
    fun `signed replay immediately follows moderation despite a warm public page`() = testApplication {
        val id = seed("map", 1)
        val clock = TestTimeSource()
        val storage = mockk<R2Client>()
        coEvery { storage.presignedGetUrl("replays/$id.krpz", 5.minutes) } returns "https://storage.example/replay"
        setupAdminRoutes(r2Client = storage, publicClock = clock)
        val raw = createClient { followRedirects = false }
        raw.get("/v1/maps")

        val download = raw.get("/v1/maps/map/replay")
        transaction { MapRecordsTable.update({ MapRecordsTable.id eq id }) { it[flagged] = true } }
        val withdrawn = raw.get("/v1/maps/map/replay")
        clock += 15.seconds
        val refreshed = raw.get("/v1/maps").json()

        assertEquals(HttpStatusCode.TemporaryRedirect, download.status)
        assertEquals("https://storage.example/replay", download.headers[HttpHeaders.Location])
        assertEquals("no-store", download.headers[HttpHeaders.CacheControl])
        assertEquals(HttpStatusCode.NotFound, withdrawn.status)
        assertNull(withdrawn.headers[HttpHeaders.Location])
        assertTrue(refreshed["items"]!!.jsonArray.isEmpty())
    }

    @Test
    fun `public overload sheds a request and recovers when permits are released`() = testApplication {
        val id = seed("busy", 1)
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val count = java.util.concurrent.atomic.AtomicInteger()
        val storage = mockk<R2Client>()
        coEvery { storage.presignedGetUrl("replays/$id.krpz", 5.minutes) } coAnswers {
            if (count.incrementAndGet() == 4) blocked.complete(Unit)
            release.await()
            "https://storage.example/replay"
        }
        setupAdminRoutes(r2Client = storage)
        val raw = createClient { followRedirects = false }

        val (overloaded, completed) = coroutineScope {
            val downloads = List(4) { async { raw.get("/v1/maps/busy/replay") } }
            val response = try {
                withTimeout(10.seconds) { blocked.await() }
                raw.get("/v1/maps")
            } finally {
                release.complete(Unit)
            }
            response to downloads.awaitAll()
        }
        val recovered = raw.get("/v1/maps")

        assertEquals(HttpStatusCode.ServiceUnavailable, overloaded.status)
        assertEquals("1", overloaded.headers[HttpHeaders.RetryAfter])
        assertTrue(completed.all { it.status == HttpStatusCode.TemporaryRedirect })
        assertEquals(HttpStatusCode.OK, recovered.status)
    }

    @Test
    fun `published contract describes the public representations`() = testApplication {
        setupAdminRoutes()
        seed("ranked", 1)

        val contract = client.get("/v1/openapi.json").json()
        val run = client.get("/v1/world-records").json()["items"]!!.jsonArray.single().jsonObject
        val missing = client.get("/v1/missing")
        val schemas = contract["components"]!!.jsonObject["schemas"]!!.jsonObject

        assertEquals(schemas["Run"]!!.jsonObject["properties"]!!.jsonObject.keys, run.keys)
        assertEquals(setOf("/v1/maps", "/v1/world-records", "/v1/maps/{map}/leaderboard", "/v1/maps/{map}/replay"),
            contract["paths"]!!.jsonObject.keys)
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(404, missing.json()["status"]!!.jsonPrimitive.int)
    }
}
