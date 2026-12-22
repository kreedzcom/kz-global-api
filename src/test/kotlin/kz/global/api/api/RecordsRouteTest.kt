package kz.global.api.api

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.DeleteObjectRequest
import aws.sdk.kotlin.services.s3.model.DeleteObjectResponse
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.*
import kz.global.api.config.R2Config
import kz.global.api.db.tables.*
import kz.global.api.domain.replays.FakeR2Client
import kz.global.api.domain.replays.KrpFixtures
import kz.global.api.domain.replays.KrpRejectReason
import kz.global.api.storage.R2Client
import kz.global.api.support.TestDatabase
import kz.global.api.support.adminAuth
import kz.global.api.support.setupAdminRoutes
import kz.global.api.util.uuidV7
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.upsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.core.eq
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import kotlin.test.*

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordsRouteTest {

    private var serverId = 0
    private var pluginVersionId = 0
    private val steamid = "STEAM_0:0:44444"

    @BeforeAll
    fun setupClass() {
        TestDatabase.connect()
    }

    @BeforeEach
    fun setup() {
        TestDatabase.truncateAll()
        transaction {
            serverId = GameServersTable.insert {
                it[name] = "test-server"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
            pluginVersionId = PluginVersionsTable.insert {
                it[semver] = "1.0.0"
                it[checksumLinux] = ByteArray(16)
                it[checksumWindows] = ByteArray(16)
            }[PluginVersionsTable.id]
            val sid = steamid
            PlayersTable.upsert(PlayersTable.steamid) {
                it[PlayersTable.steamid] = sid
                it[lastNickname] = "RouteTestPlayer"
            }
        }
    }

    private fun insertRecord(
        map: String = "kz_canyon",
        timeMs: Long = 30_000L,
        checkpoints: Int = 0,
        gochecks: Int = 0,
        flagged: Boolean = false,
        localUid: String? = null,
        steamidOverride: String? = null,
    ): kotlin.uuid.Uuid {
        val id = uuidV7()
        // Capture class fields before entering lambdas whose receiver type shadows these names.
        val srvId = serverId
        val pvId = pluginVersionId
        val sid = steamidOverride ?: steamid
        val uid = localUid ?: "uid-${id}"
        transaction {
            MapsTable.insertIgnore { it[name] = map }
            if (steamidOverride != null) {
                PlayersTable.upsert(PlayersTable.steamid) {
                    it[PlayersTable.steamid] = sid
                    it[lastNickname] = "Player"
                }
            }
            MapRecordsTable.insert {
                it[MapRecordsTable.id] = id
                it[MapRecordsTable.serverId] = srvId
                it[MapRecordsTable.playerSteamid] = sid
                it[MapRecordsTable.mapName] = map
                it[MapRecordsTable.timeMs] = timeMs
                it[MapRecordsTable.checkpoints] = checkpoints
                it[MapRecordsTable.gochecks] = gochecks
                it[MapRecordsTable.localUid] = uid
                it[MapRecordsTable.pluginVersionId] = pvId
                it[MapRecordsTable.flagged] = flagged
            }
        }
        return id
    }

    // ─── Authentication ───────────────────────────────────────────────────────

    @Test
    fun `GET records requires admin auth`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/records")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    // ─── GET /admin/records ───────────────────────────────────────────────────

    @Test
    fun `GET records returns empty list when no records exist`() = testApplication {
        setupAdminRoutes()

        val response = client.get("/admin/records") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(0, body["items"]!!.jsonArray.size)
        assertEquals(0, body["total_count"]!!.jsonPrimitive.long)
    }

    @Test
    fun `GET records returns all records`() = testApplication {
        setupAdminRoutes()
        insertRecord("kz_a")
        insertRecord("kz_b")

        val response = client.get("/admin/records") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(2, Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray.size)
    }

    @Test
    fun `GET records with flagged=true returns only flagged records`() = testApplication {
        setupAdminRoutes()
        insertRecord("kz_a", flagged = false)
        insertRecord("kz_b", flagged = true)

        val response = client.get("/admin/records?flagged=true") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray
        assertEquals(1, body.size)
        assertTrue(body[0].jsonObject["flagged"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `GET records with map filter returns only matching records`() = testApplication {
        setupAdminRoutes()
        insertRecord("kz_canyon")
        insertRecord("kz_bhop")

        val response = client.get("/admin/records?map=kz_canyon") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray
        assertEquals(1, body.size)
        assertEquals("kz_canyon", body[0].jsonObject["map_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `GET records paginates results`() = testApplication {
        setupAdminRoutes()
        repeat(3) { insertRecord("kz_page_$it") }

        val response = client.get("/admin/records?page=0&size=2") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(2, body["items"]!!.jsonArray.size)
        assertEquals(3, body["total_count"]!!.jsonPrimitive.long)
        assertEquals(2, body["total_pages"]!!.jsonPrimitive.int)
    }

    @Test
    fun `GET records with has_replay=true returns only records with replay`() = testApplication {
        setupAdminRoutes()
        val withReplay = insertRecord("kz_replay")
        insertRecord("kz_no_replay")
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq withReplay }) {
                it[MapRecordsTable.replayR2Key] = "replays/$withReplay.krpz"
            }
        }

        val response = client.get("/admin/records?has_replay=true") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray
        assertEquals(1, body.size)
        assertTrue(body[0].jsonObject["has_replay"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `GET records search matches player nickname`() = testApplication {
        setupAdminRoutes()
        insertRecord("kz_search")

        val response = client.get("/admin/records?search=RouteTest") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(1, Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray.size)
    }

    @Test
    fun `GET records search matches time_ms`() = testApplication {
        setupAdminRoutes()
        insertRecord("kz_time", timeMs = 84_191L)

        val response = client.get("/admin/records?search=84191") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val items = Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray
        assertEquals(1, items.size)
        assertEquals(84_191L, items[0].jsonObject["time_ms"]!!.jsonPrimitive.long)
    }

    @Test
    fun `GET records includes player nickname`() = testApplication {
        setupAdminRoutes()
        insertRecord("kz_nick")

        val response = client.get("/admin/records") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val item = Json.parseToJsonElement(response.bodyAsText()).jsonObject["items"]!!.jsonArray.single()
        assertEquals("RouteTestPlayer", item.jsonObject["player_nickname"]!!.jsonPrimitive.content)
    }

    @Test
    fun `GET record replay requires admin auth`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord("kz_replay_auth")

        val response = client.get("/admin/records/$id/replay")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `GET record replay returns bytes when replay exists`() = testApplication {
        val r2 = FakeR2Client()
        setupAdminRoutes(r2Client = r2)
        val id = insertRecord("kz_replay_bytes")
        val payload = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x01)
        val r2Key = "replays/$id.krpz"
        r2.getResponses[r2Key] = payload
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq id }) {
                it[MapRecordsTable.replayR2Key] = r2Key
            }
        }

        val response = client.get("/admin/records/$id/replay") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertContentEquals(payload, response.bodyAsBytes())
        assertEquals("inline", response.headers[HttpHeaders.ContentDisposition])
    }

    @Test
    fun `GET record replay returns 404 when replay missing`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord("kz_no_replay_file")

        val response = client.get("/admin/records/$id/replay") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    // ─── PATCH /admin/records/{id} ────────────────────────────────────────────

    @Test
    fun `unflag cannot promote a rejected replay until its evidence validates`() = testApplication {
        val storage = FakeR2Client()
        setupAdminRoutes(r2Client = storage)
        val id = insertRecord(flagged = true)
        val key = "replays/$id.krpz"
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq id }) {
                it[flagReason] = KrpRejectReason.DECODE
                it[replayR2Key] = key
                it[leaderboardPending] = false
            }
        }
        suspend fun unflag() = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"flagged":false}""")
        }

        // A truncated Zstd stream still passes the upload assembler’s magic check.
        val valid = KrpFixtures.compress(steamid, "kz_canyon", 0, 0)
        storage.put(key, valid.copyOf(valid.size - 1))
        val response = unflag()
        transaction {
            assertEquals(0L, GlobalBestTimesTable.selectAll().count())
            assertEquals(0L, BestProRecordsTable.selectAll().count())
            assertTrue(MapRecordsTable.selectAll().single()[MapRecordsTable.flagged])
        }
        assertEquals(HttpStatusCode.Conflict, response.status)

        storage.put(key, KrpFixtures.compress(steamid, "kz_other", 0, 0))
        assertEquals(HttpStatusCode.Conflict, unflag().status)

        storage.put(key, valid)
        assertEquals(HttpStatusCode.NoContent, unflag().status)
        transaction {
            assertEquals(id, GlobalBestTimesTable.selectAll().single()[GlobalBestTimesTable.recordId])
            assertNull(MapRecordsTable.selectAll().single()[MapRecordsTable.flagReason])
        }
    }

    @Test
    fun `unflag allows a manual flag on a record without retained evidence`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord(flagged = true)
        val response = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"flagged":false}""")
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    @Test
    fun `PATCH record sets flagged to true`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord(flagged = false)

        val response = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"flagged":true}""")
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        val isFlagged = transaction {
            MapRecordsTable.selectAll()
                .where { MapRecordsTable.id eq id }
                .single()[MapRecordsTable.flagged]
        }
        assertTrue(isFlagged)
    }

    @Test
    fun `PATCH flagging record preserves replay for admin review`() = testApplication {
        val r2 = FakeR2Client()
        setupAdminRoutes(r2Client = r2)
        val map = "kz_flag_replay"
        val id = insertRecord(map = map, timeMs = 20_000L, localUid = "uid-global-best")
        val r2Key = "replays/$id.krpz"
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq id }) {
                it[MapRecordsTable.replayR2Key] = r2Key
            }
            BestProRecordsTable.insert {
                it[playerSteamid] = steamid
                it[mapName] = map
                it[recordId] = id
            }
            GlobalBestTimesTable.insert {
                it[mapName] = map
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = id
            }
        }

        val response = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"flagged":true}""")
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        assertTrue(r2.deleteCalls.isEmpty())
        val savedKey = transaction {
            MapRecordsTable.selectAll()
                .where { MapRecordsTable.id eq id }
                .single()[MapRecordsTable.replayR2Key]
        }
        assertEquals(r2Key, savedKey)
    }

    @Test
    fun `PATCH record sets reviewed to true`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord()

        val response = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"reviewed":true}""")
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        val reviewed = transaction {
            MapRecordsTable.selectAll()
                .where { MapRecordsTable.id eq id }
                .single()[MapRecordsTable.reviewed]
        }
        assertTrue(reviewed)
    }

    @Test
    fun `correcting the winning time refreshes the connected server map snapshot`() = testApplication {
        val registry = kz.global.api.ws.ConnectedServersRegistry()
        val (session, sent) = kz.global.api.support.mockSession()
        session.currentMap = "kz_canyon"
        registry.register(session)
        setupAdminRoutes(registry = registry)
        val id = insertRecord(timeMs = 30_000L)
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_canyon"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = id
            }
        }

        val response = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"time_ms":25000}""")
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
        val info = sent().single { it.msgType == kz.global.api.ws.MsgType.MAP_INFO }.data.jsonObject
        assertEquals("kz_canyon", info.getValue("map_name").jsonPrimitive.content)
        assertEquals(25_000L, info.getValue("global_best_pro_time_ms").jsonPrimitive.long)
    }

    @Test
    fun `PATCH record updates time_ms`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord(timeMs = 50_000L)

        val response = client.patch("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"time_ms":25000}""")
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        val time = transaction {
            MapRecordsTable.selectAll()
                .where { MapRecordsTable.id eq id }
                .single()[MapRecordsTable.timeMs]
        }
        assertEquals(25_000L, time)
    }

    @Test
    fun `PATCH record with invalid UUID returns 400`() = testApplication {
        setupAdminRoutes()

        val response = client.patch("/admin/records/not-a-uuid") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"flagged":true}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `PATCH non-existent record returns 404`() = testApplication {
        setupAdminRoutes()

        val response = client.patch("/admin/records/${uuidV7()}") {
            header(HttpHeaders.Authorization, adminAuth())
            contentType(ContentType.Application.Json)
            setBody("""{"flagged":true}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `removing the final global best time clears the connected server map snapshot`() = testApplication {
        val registry = kz.global.api.ws.ConnectedServersRegistry()
        val (session, sent) = kz.global.api.support.mockSession()
        session.currentMap = "kz_canyon"
        registry.register(session)
        setupAdminRoutes(registry = registry)
        val id = insertRecord(timeMs = 30_000L)
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_canyon"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = id
            }
        }

        val response = client.delete("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
        val info = sent().single { it.msgType == kz.global.api.ws.MsgType.MAP_INFO }.data.jsonObject
        assertEquals("kz_canyon", info.getValue("map_name").jsonPrimitive.content)
        assertNull(info["global_best_pro_time_ms"]?.jsonPrimitive?.longOrNull)
        assertNull(info["global_best_pro_steamid"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `DELETE promotes the next fastest run to global best time`() = testApplication {
        setupAdminRoutes()
        val globalBestId = insertRecord(map = "kz_promote", timeMs = 20_000L, localUid = "uid-global-best")
        val nextId = insertRecord(map = "kz_promote", timeMs = 25_000L, localUid = "uid-next", steamidOverride = "STEAM_0:0:55555")
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_promote"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = globalBestId
            }
        }

        val response = client.delete("/admin/records/$globalBestId") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        val newGlobalBest = transaction {
            GlobalBestTimesTable.selectAll()
                .where { GlobalBestTimesTable.mapName eq "kz_promote" }
                .single()[GlobalBestTimesTable.recordId]
        }
        assertEquals(nextId, newGlobalBest)
    }

    // ─── DELETE /admin/records/{id} ───────────────────────────────────────────

    @Test
    fun `DELETE record removes replay from R2 when key present`() = testApplication {
        val config = R2Config(
            endpoint = "https://r2.example.com",
            accessKeyId = "key",
            secretAccessKey = "secret",
            bucket = "test-bucket",
        )
        val mockS3 = mockk<S3Client>(relaxed = true)
        coEvery { mockS3.deleteObject(any<DeleteObjectRequest>()) } returns DeleteObjectResponse {}
        val r2 = R2Client(config, mockS3)
        setupAdminRoutes(r2Client = r2)
        val id = insertRecord()
        val r2Key = "replays/$id.krpz"
        transaction {
            MapRecordsTable.update({ MapRecordsTable.id eq id }) {
                it[MapRecordsTable.replayR2Key] = r2Key
            }
        }

        val response = client.delete("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        coVerify(exactly = 1) {
            mockS3.deleteObject(match<DeleteObjectRequest> {
                it.bucket == "test-bucket" && it.key == r2Key
            })
        }
    }

    @Test
    fun `DELETE record removes it from the database`() = testApplication {
        setupAdminRoutes()
        val id = insertRecord()

        val response = client.delete("/admin/records/$id") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        val count = transaction {
            MapRecordsTable.selectAll()
                .where { MapRecordsTable.id eq id }
                .count()
        }
        assertEquals(0L, count)
    }

    @Test
    fun `DELETE non-existent record returns 404`() = testApplication {
        setupAdminRoutes()

        val response = client.delete("/admin/records/${uuidV7()}") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `DELETE record with invalid UUID returns 400`() = testApplication {
        setupAdminRoutes()

        val response = client.delete("/admin/records/bad-uuid") {
            header(HttpHeaders.Authorization, adminAuth())
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
