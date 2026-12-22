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
import kotlin.time.Instant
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

    private fun seed(map: String, player: Int, category: String = "pro", globalBest: Boolean = true,
                     pending: Boolean = false, best: Boolean = true): Uuid = transaction {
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
        if (best) {
            if (category == "pro") BestProRecordsTable.insert {
                it[playerSteamid] = sid; it[mapName] = map; it[recordId] = runId
            } else BestNubRecordsTable.insert {
                it[playerSteamid] = sid; it[mapName] = map; it[recordId] = runId
            }
        }
        if (globalBest) GlobalBestTimesTable.insert {
            it[mapName] = map
            it[GlobalBestTimesTable.category] = category
            it[recordId] = runId
        }
        runId
    }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `Global Best Times sorts all columns in both directions across page boundaries`() = testApplication {
        setupAdminRoutes()
        val a = seed("a", 3)
        val b = seed("a", 1, "nub")
        val c = seed("b", 1)
        val d = seed("c", 2, "nub")
        transaction {
            PlayersTable.update({ PlayersTable.steamid eq "STEAM_0:0:3" }) { it[lastNickname] = "Alice" }
            MapRecordsTable.update({ MapRecordsTable.id eq b }) {
                it[timeMs] = 900
                it[checkpoints] = 12
                it[gochecks] = 2
            }
            MapRecordsTable.update({ MapRecordsTable.id eq d }) {
                it[timeMs] = 12_000
                it[checkpoints] = 3
                it[gochecks] = 10
            }
        }
        val orders = mapOf(
            "map" to listOf(b, a, c, d), "-map" to listOf(d, c, b, a),
            "jumper" to listOf(a, b, c, d), "-jumper" to listOf(d, b, c, a),
            "category" to listOf(b, d, a, c), "-category" to listOf(a, c, b, d),
            "time" to listOf(b, a, c, d), "-time" to listOf(d, a, c, b),
            "checkpoints" to listOf(a, c, d, b), "-checkpoints" to listOf(b, d, a, c),
            "gochecks" to listOf(a, c, b, d), "-gochecks" to listOf(d, b, a, c),
        )

        for ((sort, expected) in orders) {
            var url = "/v1/global-best-times?limit=1&sort=$sort"
            val ids = expected.map {
                val response = client.get(url)
                assertEquals(HttpStatusCode.OK, response.status, url)
                url = response.headers[HttpHeaders.Link]?.substringAfter('<')?.substringBefore('>').orEmpty()
                if (url.isNotEmpty() && sort != "map") assertContains(url, "sort=$sort")
                response.json().getValue("items").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
            }

            assertEquals(expected.map(Uuid::toString), ids, sort)
            assertEquals("", url, sort)
        }
    }

    @Test
    fun `existing map cursors work with both implicit and explicit default sort`() = testApplication {
        setupAdminRoutes()
        seed("a", 1)
        val nextId = seed("b", 2)
        val cursor = PublicQuery.parse(PublicResource.GLOBAL_BEST_TIMES, null, Parameters.Empty).cursor(listOf("a", "pro"))

        val implicit = client.get("/v1/global-best-times?cursor=$cursor")
        val explicit = client.get("/v1/global-best-times?cursor=$cursor&sort=map")
        val descending = client.get("/v1/global-best-times?cursor=$cursor&sort=-map")

        assertEquals(implicit.json(), explicit.json())
        assertEquals(nextId.toString(), implicit.json()["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.BadRequest, descending.status)
    }

    @Test
    fun `Best Times preserves sort and filters and rejects mismatched cursors`() = testApplication {
        setupAdminRoutes()
        val firstId = seed("b", 1, "nub")
        val lastId = seed("a", 2, "nub")
        val pruned = seed("c", 1, "nub")
        seed("a", 1)
        seed("d", 3, "nub", pending = true)
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq firstId }) { it[timeMs] = 15_000 }
            MapRecordsTable.update({ MapRecordsTable.id eq pruned }) { it[replayR2Key] = null }
        }

        val first = client.get("/v1/global-best-times?category=nub&has_replay=true&sort=-time&limit=1")
        val link = first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')
        val last = client.get(link).json()
        val reversed = client.get(link.replace("sort=-time", "sort=time"))
        val changed = client.get(link.replace("sort=-time", "sort=-checkpoints"))
        val unfiltered = client.get(link.replace("has_replay=true&", ""))

        assertContains(link, "sort=-time")
        assertContains(link, "category=nub")
        assertContains(link, "has_replay=true")
        assertEquals(firstId.toString(), first.json()["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(lastId.toString(), last["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, last["next_cursor"])
        for (response in listOf(reversed, changed, unfiltered)) assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `only global best times accept a single supported sort and a valid sort key`() = testApplication {
        setupAdminRoutes()
        val query = PublicQuery.parse(PublicResource.GLOBAL_BEST_TIMES, null, parametersOf("sort", "time"))
        val malformed = query.cursor(listOf("invalid", "a", "pro"))
        val invalid = listOf(
            "global-best-times?sort=unknown", "global-best-times?sort=--time", "global-best-times?sort=time&sort=map",
            "global-best-times?sort=time&cursor=$malformed", "replays?sort=time", "players?sort=jumper",
        )

        val responses = invalid.map { client.get("/v1/$it") }

        responses.forEachIndexed { index, response -> assertEquals(HttpStatusCode.BadRequest, response.status, invalid[index]) }
    }

    @Test
    fun `record HEAD describes the UTF-8 GET representation and has an empty body`() = testApplication {
        setupAdminRoutes()
        val id = seed("ranked", 1)
        transaction { PlayersTable.update { it[lastNickname] = "Léa 雪" } }
        val url = "/v1/records/$id"

        val get = client.get(url)
        val head = client.head(url)
        val json = get.bodyAsText()

        assertEquals(HttpStatusCode.OK, get.status)
        assertEquals(HttpStatusCode.OK, head.status)
        assertContains(json, "Léa 雪")
        assertEquals(JsonNull, Json.parseToJsonElement(json).jsonObject.getValue("community_name"))
        assertEquals(json.encodeToByteArray().size.toLong(), head.contentLength())
        assertEquals(get.contentType(), head.contentType())
        assertEquals("no-store", head.headers[HttpHeaders.CacheControl])
        assertEquals("", head.bodyAsText())
    }

    @Test
    fun `public documentation serves its bundled UI and only public contract components`() = testApplication {
        setupAdminRoutes()

        val page = client.get("/v1/docs")
        val html = page.bodyAsText()
        val init = client.get("/v1/docs/init.js").bodyAsText()
        val contract = client.get("/v1/openapi.json").json()
        val components = contract.getValue("components").jsonObject

        assertEquals(HttpStatusCode.OK, page.status)
        for (asset in listOf("swagger-ui.css", "swagger-ui-bundle.js", "init.js")) {
            assertContains(html, "/v1/docs/$asset")
            assertEquals(HttpStatusCode.OK, client.get("/v1/docs/$asset").status, asset)
        }
        assertContains(init, "/v1/openapi.json")
        assertEquals(JsonArray(emptyList()), contract["security"])
        assertEquals(setOf("parameters", "schemas", "responses"), components.keys)
        val fields = mapOf(
            "Run" to setOf("id", "map", "category", "steamid", "nickname", "time_ms", "checkpoints", "gochecks", "has_replay"),
            "ReplayRun" to setOf("id", "map", "category", "steamid", "nickname", "time_ms", "checkpoints", "gochecks", "has_replay", "submitted_at"),
            "ReplayPage" to setOf("items", "next_cursor"),
            "RankedMap" to setOf("name"),
            "RankedPlayer" to setOf("steamid", "nickname"),
            "RankedOverview" to setOf("ranked_maps", "ranked_players", "global_best_times", "global_best_time_replays"),
            "MapPage" to setOf("items", "next_cursor", "total_count"),
            "PlayerPage" to setOf("items", "next_cursor"),
            "CategoryCounts" to setOf("pro", "nub"),
            "PlayerStats" to setOf("steamid", "nickname", "last_seen_at", "first_seen_at", "last_run_at",
                "maps", "personal_bests", "global_best_times", "runs"),
            "NumberedPlayers" to setOf("page", "total_count", "total_pages", "items"),
            "NumberedBests" to setOf("page", "total_count", "total_pages", "items", "player"),
            "RunPage" to setOf("items", "next_cursor"),
            "Problem" to setOf("title", "status", "detail"),
        )
        val schemas = components.getValue("schemas").jsonObject
        val detail = schemas.getValue("RecordDetail").jsonObject.getValue("allOf").jsonArray
        assertEquals("#/components/schemas/Run", detail.first().jsonObject.getValue("\$ref").jsonPrimitive.content)
        assertEquals(setOf("community_name"), detail.last().jsonObject.getValue("properties").jsonObject.keys)
        assertEquals(fields.keys + "RecordDetail", schemas.keys)
        fields.forEach { (name, properties) ->
            assertEquals(properties, schemas.getValue(name).jsonObject.getValue("properties").jsonObject.keys, name)
        }
    }

    @Test
    fun `every documented resource advertises the same methods in the app`() = testApplication {
        setupAdminRoutes()
        val paths = client.get("/v1/openapi.json").json().getValue("paths").jsonObject

        for ((template, operations) in paths) {
            val url = template.replace("{map}", "ranked").replace("{steamid}", "STEAM_0:0:1")
                .replace("{id}", "00000000-0000-0000-0000-000000000001")

            val options = client.options(url)

            assertEquals(HttpStatusCode.NoContent, options.status, template)
            val allowed = options.headers[HttpHeaders.Allow]!!.lowercase().split(", ").toSet()
            assertEquals(operations.jsonObject.keys, allowed, template)
        }
    }

    @Test
    fun `recent replays include eligible non-best runs and exclude unavailable replays`() = testApplication {
        val older = seed("kz_replay", 1)
        val recent = seed("kz_replay", 2, globalBest = false, best = false)
        val flagged = seed("kz_replay", 3, globalBest = false)
        val expired = seed("kz_replay", 4, globalBest = false)
        seed("kz_replay", 5, globalBest = false, pending = true)
        val submitted = Instant.parse("2026-10-24T11:00:00Z")
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq older }) { it[createdAt] = Instant.parse("2026-10-24T10:00:00Z") }
            MapRecordsTable.update({ MapRecordsTable.id eq recent }) { it[createdAt] = submitted }
            MapRecordsTable.update({ MapRecordsTable.id eq flagged }) { it[MapRecordsTable.flagged] = true }
            MapRecordsTable.update({ MapRecordsTable.id eq expired }) { it[replayR2Key] = null }
        }
        val storage = mockk<R2Client>()
        coEvery { storage.presignedGetUrl("replays/$recent.krpz", 5.minutes) } returns "https://storage.example/recent"
        setupAdminRoutes(r2Client = storage)
        val raw = createClient { followRedirects = false }

        val feed = client.get("/v1/replays")
        val rows = feed.json().getValue("items").jsonArray.map { it.jsonObject }
        val download = raw.get("/v1/records/${rows.first().getValue("id").jsonPrimitive.content}/replay")
        val missing = client.get("/v1/records/$expired/replay")

        assertEquals(HttpStatusCode.OK, feed.status)
        assertEquals("public, max-age=15", feed.headers[HttpHeaders.CacheControl])
        assertEquals(listOf(recent, older).map(Uuid::toString), rows.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(submitted.toString(), rows.first().getValue("submitted_at").jsonPrimitive.content)
        assertEquals(HttpStatusCode.TemporaryRedirect, download.status)
        assertEquals("https://storage.example/recent", download.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, missing.status)
    }

    @Test
    fun `best only replays select the newest current Best Time across categories`() = testApplication {
        setupAdminRoutes()
        val pro = seed("kz_featured", 1)
        val nub = seed("kz_featured", 2, "nub")
        val newerNonBest = seed("kz_featured", 3, "nub", globalBest = false)
        transaction {
            listOf(pro, nub, newerNonBest).forEachIndexed { index, recordId ->
                val submitted = Instant.parse("2026-10-24T11:00:0${index}Z")
                MapRecordsTable.update({ MapRecordsTable.id eq recordId }) { it[createdAt] = submitted }
            }
        }

        val first = client.get("/v1/replays?best_only=true&limit=1")
        val nextLink = first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')
        val second = client.get(nextLink)
        val wrongScope = client.get(nextLink.replace("best_only=true&", ""))
        val onlyPro = client.get("/v1/replays?map=kz_featured&category=pro&best_only=true")
        val invalid = client.get("/v1/replays?best_only=yes")

        assertEquals(nub.toString(), first.json()["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(pro.toString(), second.json()["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(onlyPro.json()["items"], second.json()["items"])
        assertContains(nextLink, "best_only=true")
        assertEquals(HttpStatusCode.BadRequest, wrongScope.status)
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
    }

    @Test
    fun `recent replay cursors preserve exact map and category across timestamp ties`() = testApplication {
        setupAdminRoutes()
        val tied = listOf(seed("kz_tie", 1, "nub"), seed("kz_tie", 2, "nub", globalBest = false))
        seed("kz_tie", 3, "pro")
        seed("kz_other", 4, "nub")
        transaction {
            for (recordId in tied)
                MapRecordsTable.update({ MapRecordsTable.id eq recordId }) { it[createdAt] = Instant.parse("2026-10-24T11:00:00.123456Z") }
        }

        val first = client.get("/v1/replays?category=nub&map=kz_tie&limit=1")
        val nextLink = first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')
        val next = client.get(nextLink).json()
        val firstPage = first.json()
        val cursor = firstPage.getValue("next_cursor").jsonPrimitive.content
        val wrongScope = client.get("/v1/replays?category=pro&map=kz_tie&limit=1&cursor=$cursor")

        assertContains(nextLink, "category=nub")
        assertContains(nextLink, "map=kz_tie")
        val ids = listOf(firstPage, next).map { it.getValue("items").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(tied.map(Uuid::toString).sortedDescending(), ids)
        assertEquals(JsonNull, next["next_cursor"])
        assertEquals(HttpStatusCode.BadRequest, wrongScope.status)
    }

    @Test
    fun `numbered map pages count distinct eligible maps and support cursor continuation`() = testApplication {
        setupAdminRoutes()
        seed("a", 1)
        seed("a", 2, "nub")
        seed("b", 1, pending = true)
        seed("c", 1)
        seed("d", 1, "nub")

        val first = client.get("/v1/maps?limit=1").json()
        val second = client.get("/v1/maps?limit=1&page=2")
        val last = client.get(second.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')).json()
        val partial = client.get("/v1/maps?limit=2&page=2").json()
        val outside = client.get("/v1/maps?limit=20&page=2147483647").json()

        fun names(page: JsonObject) = page.getValue("items").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(listOf("a"), names(first))
        assertEquals(listOf("c"), names(second.json()))
        assertEquals(listOf("d"), names(last))
        assertEquals(last, partial)
        assertEquals(JsonNull, last["next_cursor"])
        assertTrue(names(outside).isEmpty())
        for (page in listOf(first, second.json(), last, outside)) assertEquals(JsonPrimitive(3), page["total_count"])
    }

    @Test
    fun `map pages reject invalid or ambiguous numbers and replay feeds remain cursor only`() = testApplication {
        setupAdminRoutes()
        seed("a", 1)
        seed("b", 1)
        val cursor = client.get("/v1/maps?limit=1").json().getValue("next_cursor").jsonPrimitive.content

        val invalid = listOf("0", "-1", "1.5", "2147483648", "1&page=2", "1&cursor=$cursor")
            .map { client.get("/v1/maps?page=$it") } + client.get("/v1/replays?page=2")

        invalid.forEach { assertEquals(HttpStatusCode.BadRequest, it.status) }
    }

    @Test
    fun `collections page eligible data with a stable tie break and scoped cursors`() = testApplication {
        setupAdminRoutes()
        seed("a", 2)
        seed("a", 1, globalBest = false)
        seed("a", 3, "nub")
        seed("b", 1)
        seed("private", 1, pending = true)

        val maps = client.get("/v1/maps").json()["items"]!!.jsonArray
        val first = client.get("/v1/maps/a/leaderboard?limit=1")
        val next = first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')
        val second = client.get(next).json()
        val cursor = first.json()["next_cursor"]!!.jsonPrimitive.content
        val wrongMap = client.get("/v1/maps/b/leaderboard?cursor=$cursor")
        val nub = client.get("/v1/global-best-times?category=nub").json()["items"]!!.jsonArray
        val globalBestPage = client.get("/v1/global-best-times?limit=1")
        val globalBestNext = client.get(globalBestPage.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>'))

        assertEquals(listOf("a", "b"), maps.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals("Player 1", first.json()["items"]!!.jsonArray.single().jsonObject["nickname"]!!.jsonPrimitive.content)
        assertEquals("Player 2", second["items"]!!.jsonArray.single().jsonObject["nickname"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, second["next_cursor"])
        assertEquals(HttpStatusCode.BadRequest, wrongMap.status)
        assertEquals("Player 3", nub.single().jsonObject["nickname"]!!.jsonPrimitive.content)
        assertEquals("pro", globalBestNext.json()["items"]!!.jsonArray.single().jsonObject["category"]!!.jsonPrimitive.content)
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
        val run = client.get("/v1/global-best-times").json()["items"]!!.jsonArray.single().jsonObject
        val missing = client.get("/v1/missing")
        val schemas = contract["components"]!!.jsonObject["schemas"]!!.jsonObject

        assertEquals(schemas["Run"]!!.jsonObject["properties"]!!.jsonObject.keys, run.keys)
        assertEquals(
            setOf("/v1/maps", "/v1/global-best-times", "/v1/replays", "/v1/maps/{map}/leaderboard", "/v1/maps/{map}/replay",
                "/v1/players", "/v1/players/{steamid}/personal-bests", "/v1/records/{id}", "/v1/records/{id}/replay", "/v1/overview"),
            contract["paths"]!!.jsonObject.keys,
        )
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(404, missing.json()["status"]!!.jsonPrimitive.int)
    }

    @Test
    fun `numbered players count only eligible records and search literal names across pages`() = testApplication {
        setupAdminRoutes()
        seed("kz_one", 1)
        seed("kz_one", 1, "nub", globalBest = false)
        seed("kz_one", 1, globalBest = false, best = false)
        seed("kz_two", 1, pending = true)
        val flagged = seed("kz_three", 1)
        seed("other", 2, globalBest = false)
        seed("waiting", 3, pending = true)
        val joined = Instant.parse("2035-01-03T00:00:00Z")
        transaction {
            PlayersTable.update({ PlayersTable.steamid eq "STEAM_0:0:1" }) {
                it[lastNickname] = "Player_100%"
                it[lastSeenAt] = joined
            }
            MapRecordsTable.update({ MapRecordsTable.id eq flagged }) { it[MapRecordsTable.flagged] = true }
        }

        val first = client.get("/v1/players?page=1&search=PLayER&limit=1")
        val page = first.json()
        val row = page.getValue("items").jsonArray.single().jsonObject
        val second = client.get(first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')).json()
        val exact = client.get("/v1/players?page=1&search=_100%25&sort=-personal_bests").json()
        val cached = client.get("/v1/players?page=1&search=PLayER&limit=1") {
            header(HttpHeaders.IfNoneMatch, first.headers[HttpHeaders.ETag]!!)
        }

        assertEquals(JsonPrimitive(2), page["total_count"])
        assertEquals(JsonPrimitive(2), page["total_pages"])
        assertEquals(JsonPrimitive(2), second["page"])
        assertEquals(JsonPrimitive("STEAM_0:0:2"), second.getValue("items").jsonArray.single().jsonObject["steamid"])
        assertEquals(JsonPrimitive(1), exact["total_count"])
        assertEquals(JsonPrimitive(joined.toString()), row["last_seen_at"])
        assertEquals(JsonPrimitive(1), row["maps"])
        assertEquals(Json.parseToJsonElement("""{"pro":1,"nub":1}"""), row["personal_bests"])
        assertEquals(Json.parseToJsonElement("""{"pro":1,"nub":0}"""), row["global_best_times"])
        assertEquals(Json.parseToJsonElement("""{"pro":2,"nub":1}"""), row["runs"])
        assertEquals(HttpStatusCode.NotModified, cached.status)
        assertFalse("is_banned" in row)
    }

    @Test
    fun `personal best pages keep unfiltered stats for empty searches and mark standing global best times`() = testApplication {
        setupAdminRoutes()
        val pro = seed("kz_one", 1)
        seed("kz_one", 1, "nub", globalBest = false)
        seed("kz_two", 1, globalBest = false)
        val latest = Instant.parse("2035-01-02T00:00:00Z")
        transaction { MapRecordsTable.update({ MapRecordsTable.id eq pro }) { it[createdAt] = latest } }
        val url = "/v1/players/STEAM_0:0:1/personal-bests?page=1"

        val all = client.get("$url&limit=1&sort=-submitted_at").json()
        val filtered = client.get("$url&category=nub&search=KZ_ONE&sort=time").json()
        val empty = client.get("$url&search=missing").json()
        val run = all.getValue("items").jsonArray.single().jsonObject

        assertEquals(JsonPrimitive(3), all["total_count"])
        assertEquals(JsonPrimitive(true), run["is_global_best_time"])
        assertEquals(JsonPrimitive(latest.toString()), run["submitted_at"])
        assertEquals(JsonPrimitive(latest.toString()), all.getValue("player").jsonObject["last_seen_at"])
        assertEquals(JsonPrimitive(false), filtered.getValue("items").jsonArray.single().jsonObject["is_global_best_time"])
        assertEquals(all["player"], filtered["player"])
        assertEquals(all["player"], empty["player"])
        assertEquals(JsonPrimitive(0), empty["total_count"])
    }

    @Test
    fun `numbered directory sorting breaks ties by SteamID and reflects a later join after cache expiry`() = testApplication {
        val clock = TestTimeSource()
        setupAdminRoutes(publicClock = clock)
        seed("kz_one", 1)
        seed("kz_one", 2, globalBest = false)
        seed("kz_two", 2)
        val url = "/v1/players?page=1&limit=1"
        val joined = Instant.parse("2035-02-01T12:00:00Z")
        transaction { PlayersTable.update { it[lastSeenAt] = joined } }

        val first = client.get(url).json()
        val byMaps = client.get("$url&sort=-maps&search=steam_0:0:").json()
        transaction { PlayersTable.update({ PlayersTable.steamid eq "STEAM_0:0:2" }) { it[lastSeenAt] = joined + 5.minutes } }
        clock += 16.seconds
        val refreshed = client.get(url).json()
        val pastEnd = client.get("/v1/players?page=2147483647").json()

        fun onlyId(page: JsonObject) = page.getValue("items").jsonArray.single().jsonObject["steamid"]
        assertEquals(JsonPrimitive("STEAM_0:0:1"), onlyId(first))
        assertEquals(JsonPrimitive("STEAM_0:0:2"), onlyId(byMaps))
        assertEquals(JsonPrimitive("STEAM_0:0:2"), onlyId(refreshed))
        assertEquals(JsonPrimitive(2), pastEnd["total_count"])
        assertEquals(JsonArray(emptyList()), pastEnd["items"])
    }

    @Test
    fun `global best times use the new path and player sort without aliases`() = testApplication {
        setupAdminRoutes()
        seed("kz_one", 1, globalBest = false)
        seed("kz_one", 2)

        val times = client.get("/v1/global-best-times").json()
        val leaders = client.get("/v1/players?page=1&sort=-global_best_times").json()
        val oldPath = client.get("/v1/world-records")
        val oldSort = client.get("/v1/players?page=1&sort=-world_records")

        val winner = JsonPrimitive("STEAM_0:0:2")
        assertEquals(winner, times.getValue("items").jsonArray.single().jsonObject["steamid"])
        assertEquals(winner, leaders.getValue("items").jsonArray.first().jsonObject["steamid"])
        assertEquals(HttpStatusCode.NotFound, oldPath.status)
        assertEquals(HttpStatusCode.BadRequest, oldSort.status)
    }

    @Test
    fun `player page options are validated and isolated from cursor mode`() = testApplication {
        setupAdminRoutes()
        val queries = listOf("page=0", "page=1&cursor=x", "sort=maps", "search=x", "page=1&sort=unknown",
            "page=1&page=2", "page=1&search=${"x".repeat(65)}")

        val statuses = queries.map { client.get("/v1/players?$it").status }

        assertTrue(statuses.all { it == HttpStatusCode.BadRequest })
    }

    @Test
    fun `player directory and personal bests exclude pending runs and paginate both categories`() = testApplication {
        setupAdminRoutes()
        val pro = seed("a", 1)
        val nub = seed("a", 1, "nub")
        seed("b", 2)
        seed("pending", 3, pending = true)
        val player = "/v1/players/STEAM_0%3A0%3A1/personal-bests"

        val directory = client.get("/v1/players?limit=1")
        val directoryNext = client.get(directory.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>'))
        val first = client.get("$player?limit=1")
        val second = client.get(first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>'))
        val onlyNub = client.get("$player?category=nub")
        val exactMap = client.get("/v1/global-best-times?map=b")
        val malformed = client.get("/v1/players/invalid/personal-bests")

        assertEquals("STEAM_0:0:1", directory.json()["items"]!!.jsonArray.single().jsonObject["steamid"]!!.jsonPrimitive.content)
        assertEquals("STEAM_0:0:2", directoryNext.json()["items"]!!.jsonArray.single().jsonObject["steamid"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, directoryNext.json()["next_cursor"])
        assertEquals(pro.toString(), first.json()["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(nub.toString(), second.json()["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(second.json()["items"], onlyNub.json()["items"])
        assertEquals("b", exactMap.json()["items"]!!.jsonArray.single().jsonObject["map"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
    }

    @Test
    fun `record replay signs the selected retained personal best and stops after moderation`() = testApplication {
        val globalBest = seed("kz_test", 1)
        val personalBest = seed("kz_test", 2, globalBest = false)
        val storage = mockk<R2Client>()
        coEvery { storage.presignedGetUrl("replays/$personalBest.krpz", 5.minutes) } returns "https://storage.example/personal-best"
        setupAdminRoutes(r2Client = storage)
        val raw = createClient { followRedirects = false }

        transaction { MapRecordsTable.update({ MapRecordsTable.id eq personalBest }) { it[communityName] = "KZ Club" } }

        val metadata = raw.get("/v1/records/$personalBest")
        val download = raw.get("/v1/records/$personalBest/replay")
        transaction { MapRecordsTable.update({ MapRecordsTable.id eq personalBest }) { it[flagged] = true } }
        val withdrawn = raw.get("/v1/records/$personalBest/replay")
        val hidden = raw.get("/v1/records/$personalBest")

        assertEquals("KZ Club", metadata.json().getValue("community_name").jsonPrimitive.content)
        assertNotEquals(globalBest, personalBest)
        assertEquals(true, metadata.json()["has_replay"]!!.jsonPrimitive.boolean)
        assertEquals(HttpStatusCode.TemporaryRedirect, download.status)
        assertEquals("https://storage.example/personal-best", download.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, withdrawn.status)
        assertEquals(HttpStatusCode.NotFound, hidden.status)
    }

    @Test
    fun `overview counts eligible data and replay listings retain the filter across pages`() = testApplication {
        setupAdminRoutes()
        val missingReplay = seed("a", 1)
        seed("a", 1, "nub")
        seed("b", 2)
        seed("pending", 3, pending = true)
        transaction { MapRecordsTable.update({ MapRecordsTable.id eq missingReplay }) { it[replayR2Key] = null } }

        val overview = client.get("/v1/overview")
        val first = client.get("/v1/global-best-times?has_replay=true&limit=1")
        val nextLink = first.headers[HttpHeaders.Link]!!.substringAfter('<').substringBefore('>')
        val next = client.get(nextLink)
        val unfiltered = client.get(nextLink.replace("has_replay=true&", ""))

        assertEquals(JsonObject(mapOf("ranked_maps" to JsonPrimitive(2), "ranked_players" to JsonPrimitive(2),
            "global_best_times" to JsonPrimitive(3), "global_best_time_replays" to JsonPrimitive(2))), overview.json())
        assertEquals("public, max-age=300", overview.headers[HttpHeaders.CacheControl])
        assertTrue("has_replay=true" in nextLink)
        assertEquals("b", next.json()["items"]!!.jsonArray.single().jsonObject["map"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.BadRequest, unfiltered.status)
    }
}
