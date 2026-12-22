package kz.global.api.ws.handlers

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kz.global.api.db.tables.*
import kz.global.api.domain.players.PlayerBanService
import kz.global.api.api.PatchRecordRequest
import kz.global.api.domain.broadcast.BroadcastService
import kz.global.api.domain.records.LeaderboardRepairService
import kz.global.api.domain.records.RecordAdminService
import kz.global.api.domain.records.RecordService
import kz.global.api.config.R2Config
import kz.global.api.domain.replays.FakeR2Client
import kz.global.api.domain.replays.KrpFixtures
import kz.global.api.domain.replays.ReplayService
import kz.global.api.storage.R2Client
import kz.global.api.domain.replays.ReplayServiceTest
import kz.global.api.events.AuditLogger
import kz.global.api.events.KzEventBus
import kz.global.api.metrics.KzMetrics
import kz.global.api.support.TestDatabase
import kz.global.api.support.mockSession
import kz.global.api.support.testSecurityConfig
import kz.global.api.support.testWsRateLimiters
import kz.global.api.support.testWsRateLimitersStrictReplayBytes
import kz.global.api.util.uuidV7
import kz.global.api.ws.ConnectedServersRegistry
import kz.global.api.ws.MsgType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReplayChunkHandlerTest {

    private val metrics = KzMetrics(SimpleMeterRegistry(), ConnectedServersRegistry())
    private lateinit var r2: FakeR2Client
    private lateinit var replayService: ReplayService
    private lateinit var recordService: RecordService
    private lateinit var handler: ReplayChunkHandler

    private val testDispatcher = Dispatchers.Unconfined

    private var serverId = 0
    private var otherServerId = 0
    private var pluginVersionId = 0
    private val steamid = "STEAM_0:0:88888"

    @BeforeAll
    fun setupClass() {
        TestDatabase.connect()
    }

    @BeforeEach
    fun setup() {
        TestDatabase.truncateAll()
        r2 = FakeR2Client()
        replayService = ReplayService(r2, metrics, testSecurityConfig(), ioDispatcher = testDispatcher)
        recordService = RecordService(
            KzEventBus(),
            AuditLogger(),
            metrics,
            PlayerBanService(AuditLogger()),
            testSecurityConfig(),
            ioDispatcher = testDispatcher,
        )
        handler = ReplayChunkHandler(
            replayService,
            recordService,
            metrics,
            testWsRateLimiters(),
            ioDispatcher = testDispatcher,
        )

        transaction {
            serverId = GameServersTable.insert {
                it[name] = "replay-handler-server"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
            otherServerId = GameServersTable.insert {
                it[name] = "other-server"
                it[accessKey] = ByteArray(16) { 7 }
            }[GameServersTable.id]
            pluginVersionId = PluginVersionsTable.insert {
                it[semver] = "1.0.0"
                it[checksumLinux] = ByteArray(16)
                it[checksumWindows] = ByteArray(16)
            }[PluginVersionsTable.id]
            val sid = steamid
            PlayersTable.upsert(PlayersTable.steamid) {
                it[PlayersTable.steamid] = sid
                it[lastNickname] = "ReplayHandlerPlayer"
            }
        }
    }

    @Test
    fun `handle ignores malformed replay chunk shorter than header`() = runTest {
        val (session, sent) = mockSession(serverId)

        handler.handle(session, ByteArray(91))

        assertTrue(sent().isEmpty())
    }

    @Test
    fun `handle returns early when replay byte rate limit exceeded`() = runTest {
        val strictHandler = ReplayChunkHandler(
            replayService,
            recordService,
            metrics,
            testWsRateLimitersStrictReplayBytes(),
        )
        val (session, sent) = mockSession(serverId)
        val payload = ReplayServiceTest.ZSTD_MAGIC + ByteArray(8)

        strictHandler.handle(session, ReplayServiceTest.buildChunk("uid-rate", payload, 0, 2))
        strictHandler.handle(session, ReplayServiceTest.buildChunk("uid-rate", payload, 1, 2))

        assertTrue(sent().isEmpty())
    }

    @Test
    fun `handle does not ack while replay assembly is pending`() = runTest {
        val (session, sent) = mockSession(serverId)
        val uid = "uid-pending"
        val part = ReplayServiceTest.ZSTD_MAGIC + ByteArray(8)

        handler.handle(session, ReplayServiceTest.buildChunk(uid, part, 0, 2))

        assertTrue(sent().isEmpty())
    }

    @Test
    fun `handle sends FILE_ACK false on CRC mismatch`() = runTest {
        val (session, sent) = mockSession(serverId)
        val uid = "uid-bad-crc"
        val payload = ReplayServiceTest.ZSTD_MAGIC + ByteArray(4)

        handler.handle(session, ReplayServiceTest.buildChunk(uid, payload, 0, 1, badCrc = true))

        val frame = sent().single()
        assertEquals(MsgType.FILE_ACK, frame.msgType)
        assertEquals(uid, frame.data.jsonObject["local_uid"]!!.jsonPrimitive.content)
        assertFalse(frame.data.jsonObject["status"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `handle sends FILE_ACK false when no map_record for this server`() = runTest {
        insertRecord(serverId, "kz_global_bestong", "uid-no-record")
        val (session, sent) = mockSession(otherServerId)
        val uid = "uid-no-record"
        val payload = ReplayServiceTest.ZSTD_MAGIC + ByteArray(4)

        handler.handle(session, ReplayServiceTest.buildChunk(uid, payload, 0, 1))

        val frame = sent().single()
        assertEquals(MsgType.FILE_ACK, frame.msgType)
        assertFalse(frame.data.jsonObject["status"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `handle stores replay and sends FILE_ACK true on success`() = runTest {
        val recordId = insertRecord(serverId, "kz_ok", "uid-ok")
        insertBestPro(steamid, "kz_ok", recordId)
        val (session, sent) = mockSession(serverId)
        val uid = "uid-ok"
        val payload = replayFor("kz_ok")

        handler.handle(session, ReplayServiceTest.buildChunk(uid, payload, 0, 1))

        val frame = sent().single()
        assertEquals(MsgType.FILE_ACK, frame.msgType)
        assertTrue(frame.data.jsonObject["status"]!!.jsonPrimitive.boolean)
        assertEquals(1, r2.putCalls.size)
        assertTrue(r2.putCalls[0].first.startsWith("replays/$recordId/"))

        val savedKey = transaction {
            MapRecordsTable.selectAll()
                .where { MapRecordsTable.id eq recordId }
                .single()[MapRecordsTable.replayR2Key]
        }
        assertEquals(r2.putCalls.single().first, savedKey)
    }

    @Test
    fun `handle sends FILE_ACK false when R2 store fails`() = runTest {
        val failingR2 = ThrowingR2Client()
        val failingReplay = ReplayService(failingR2, metrics, testSecurityConfig(), ioDispatcher = testDispatcher)
        val failingHandler = ReplayChunkHandler(
            failingReplay,
            recordService,
            metrics,
            testWsRateLimiters(),
            ioDispatcher = testDispatcher,
        )
        val failId = insertRecord(serverId, "kz_fail", "uid-store-fail", leaderboardPending = true)
        val (session, sent) = mockSession(serverId)
        val payload = replayFor("kz_fail")

        failingHandler.handle(session, ReplayServiceTest.buildChunk("uid-store-fail", payload, 0, 1))

        val frame = sent().single()
        assertEquals(MsgType.FILE_ACK, frame.msgType)
        assertFalse(frame.data.jsonObject["status"]!!.jsonPrimitive.boolean)
        transaction {
            val row = MapRecordsTable.selectAll().where { MapRecordsTable.id eq failId }.single()
            assertTrue(row[MapRecordsTable.leaderboardPending])
            assertNull(row[MapRecordsTable.replayR2Key])
            assertEquals(0, BestProRecordsTable.selectAll().count())
        }
    }

    @Test
    fun `handle finalizes pending leaderboard after successful store`() = runTest {
        val replayRequired = ReplayService(
            r2,
            metrics,
            testSecurityConfig(requireReplayForLeaderboard = true),
            ioDispatcher = testDispatcher,
        )
        val records = RecordService(
            KzEventBus(),
            AuditLogger(),
            metrics,
            PlayerBanService(AuditLogger()),
            testSecurityConfig(requireReplayForLeaderboard = true),
            ioDispatcher = testDispatcher,
        )
        val pendingHandler = ReplayChunkHandler(
            replayRequired,
            records,
            metrics,
            testWsRateLimiters(),
            ioDispatcher = testDispatcher,
        )
        val recordId = insertRecord(serverId, "kz_pending", "uid-pending-lb", leaderboardPending = true)
        val (session, sent) = mockSession(serverId)
        val payload = KrpFixtures.compress(steamid, "kz_pending", 0, 0, version = 2L, community = "KZ Club".encodeToByteArray())

        pendingHandler.handle(session, ReplayServiceTest.buildChunk("uid-pending-lb", payload, 0, 1))

        assertTrue(sent().single().data.jsonObject["status"]!!.jsonPrimitive.boolean)
        assertTrue(sent().single().data.jsonObject["playable"]!!.jsonPrimitive.boolean)
        transaction {
            val row = MapRecordsTable.selectAll().where { MapRecordsTable.id eq recordId }.single()
            assertFalse(row[MapRecordsTable.leaderboardPending])
            assertEquals("KZ Club", row[MapRecordsTable.communityName])
            assertEquals(1, BestProRecordsTable.selectAll().count())
        }
    }

    @Test
    fun `handle skips R2 store when record is outside top 10 but still acks success`() = runTest {
        val map = "kz_skip"
        repeat(10) { i ->
            val id = insertRecord(serverId, map, "uid-top-$i", timeMs = 20_000L + i)
            insertBestPro(steamidFor(i), map, id)
        }
        val slowId = insertRecord(serverId, map, "uid-slow", timeMs = 99_000L)
        insertBestPro("STEAM_0:0:slow", map, slowId)

        val (session, sent) = mockSession(serverId)
        val payload = replayFor(map)

        handler.handle(session, ReplayServiceTest.buildChunk("uid-slow", payload, 0, 1))

        assertTrue(sent().single().data.jsonObject["status"]!!.jsonPrimitive.boolean)
        assertTrue(r2.putCalls.isEmpty())
        transaction {
            assertNull(
                MapRecordsTable.selectAll()
                    .where { MapRecordsTable.id eq slowId }
                    .single()[MapRecordsTable.replayR2Key],
            )
        }
    }

    @Test
    fun `handle flags an invalid replay, stores it, and does not promote`() = runTest {
        val recordId = insertRecord(serverId, "kz_bad", "uid-bad", leaderboardPending = true)
        val (session, sent) = mockSession(serverId)
        val payload = ReplayServiceTest.ZSTD_MAGIC + ByteArray(8)

        handler.handle(session, ReplayServiceTest.buildChunk("uid-bad", payload, 0, 1))

        assertTrue(sent().single().data.jsonObject["status"]!!.jsonPrimitive.boolean)
        assertFalse(sent().single().data.jsonObject["playable"]!!.jsonPrimitive.boolean)
        assertTrue(r2.putCalls.single().first.startsWith("replays/$recordId/"))
        transaction {
            val row = MapRecordsTable.selectAll().where { MapRecordsTable.id eq recordId }.single()
            assertTrue(row[MapRecordsTable.flagged])
            assertFalse(row[MapRecordsTable.leaderboardPending])
            assertEquals("Replay could not be decoded", row[MapRecordsTable.flagReason])
            assertEquals(0, BestProRecordsTable.selectAll().count())
        }
    }

    @Test
    fun `invalid replay evidence retries after failed storage without promotion`() = runTest {
        val unavailable = ReplayService(ThrowingR2Client(), metrics, testSecurityConfig(), ioDispatcher = testDispatcher)
        val failingHandler = ReplayChunkHandler(
            unavailable, recordService, metrics, testWsRateLimiters(), ioDispatcher = testDispatcher,
        )
        val recordId = insertRecord(serverId, "kz_retry_evidence", "uid-evidence", leaderboardPending = true)
        val (session, sent) = mockSession(serverId)
        val chunk = ReplayServiceTest.buildChunk("uid-evidence", ReplayServiceTest.ZSTD_MAGIC + ByteArray(8), 0, 1)

        failingHandler.handle(session, chunk)
        handler.handle(session, chunk)
        handler.handle(session, chunk)

        assertEquals(listOf(false, true, true), sent().map { it.data.jsonObject["status"]!!.jsonPrimitive.boolean })
        assertEquals(listOf(null, false, false), sent().map { it.data.jsonObject["playable"]?.jsonPrimitive?.booleanOrNull })
        assertTrue(r2.putCalls.single().first.startsWith("replays/$recordId/"))
        transaction {
            val record = MapRecordsTable.selectAll().where { MapRecordsTable.id eq recordId }.single()
            assertTrue(record[MapRecordsTable.flagged])
            assertEquals(0L, BestProRecordsTable.selectAll().count())
        }
    }

    @Test
    fun `overlapping invalid upload cannot replace committed ranked replay`() = runTest {
        val map = "kz_overlap"
        val uid = "uid-overlap"
        val recordId = insertRecord(serverId, map, uid, leaderboardPending = true)
        val (session, sent) = mockSession(serverId)
        val started = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        val delayedR2 = object : R2Client(R2Config("https://fake.r2", "key", "secret", "bucket"), io.mockk.mockk(relaxed = true)) {
            override suspend fun put(key: String, bytes: ByteArray) {
                started.complete(key)
                release.await()
                r2.put(key, bytes)
            }
            override suspend fun delete(key: String) = r2.delete(key)
        }
        val delayed = ReplayChunkHandler(
            ReplayService(delayedR2, metrics, testSecurityConfig(), ioDispatcher = testDispatcher),
            recordService, metrics, testWsRateLimiters(), ioDispatcher = testDispatcher,
        )

        delayed.handle(session, ReplayServiceTest.buildChunk(uid, ReplayServiceTest.ZSTD_MAGIC + ByteArray(8), 0, 1))
        val losingKey = started.await()
        handler.handle(session, ReplayServiceTest.buildChunk(uid, replayFor(map), 0, 1))
        release.complete(Unit)

        assertEquals(2, sent().size)
        assertEquals(listOf(true, false), sent().map { it.data.jsonObject["playable"]?.jsonPrimitive?.booleanOrNull })
        assertEquals(listOf(losingKey), r2.deleteCalls)
        assertEquals(2, r2.putCalls.map { it.first }.toSet().size)
        transaction {
            val record = MapRecordsTable.selectAll().where { MapRecordsTable.id eq recordId }.single()
            assertEquals(r2.putCalls.first().first, record[MapRecordsTable.replayR2Key])
            assertFalse(record[MapRecordsTable.flagged])
            assertFalse(record[MapRecordsTable.leaderboardPending])
        }
    }

    @Test
    fun `moderating a pending upload retains evidence without ranking it`() = runTest {
        val registry = ConnectedServersRegistry()
        val (session, sent) = mockSession(serverId)
        val map = "kz_moderate"
        session.currentMap = map
        registry.register(session)
        val bus = KzEventBus()
        val admin = RecordAdminService(
            LeaderboardRepairService(), replayService, r2, AuditLogger(), bus,
            BroadcastService(registry, bus, testDispatcher, backgroundScope), metrics, backgroundScope,
        )
        for ((valid, duringWrite) in listOf(true to false, false to false, true to true)) {
            val uid = "pending-$valid-$duringWrite"
            val id = insertRecord(serverId, map, uid, leaderboardPending = true)
            val receiver = if (duringWrite) {
                val storage = object : R2Client(
                    R2Config("https://fake.r2", "key", "secret", "bucket"), io.mockk.mockk(relaxed = true),
                ) {
                    override suspend fun put(key: String, bytes: ByteArray) {
                        admin.patchRecord(id, PatchRecordRequest(flagged = true))
                        r2.put(key, bytes)
                    }
                    override suspend fun delete(key: String) = r2.delete(key)
                }
                ReplayChunkHandler(
                    ReplayService(storage, metrics, testSecurityConfig(), ioDispatcher = testDispatcher),
                    recordService, metrics, testWsRateLimiters(), ioDispatcher = testDispatcher,
                )
            } else {
                admin.patchRecord(id, PatchRecordRequest(flagged = true))
                handler
            }
            val bytes = replayFor(if (valid) map else "kz_global_bestong")
            receiver.handle(session, ReplayServiceTest.buildChunk(uid, bytes, 0, 1))

            val ack = sent().single {
                it.msgType == MsgType.FILE_ACK && it.data.jsonObject["local_uid"]?.jsonPrimitive?.content == uid
            }.data.jsonObject
            assertTrue(ack.getValue("status").jsonPrimitive.boolean)
            assertFalse(ack.getValue("playable").jsonPrimitive.boolean)
            assertTrue(sent().none { it.msgType == MsgType.DEL_RECORD_NOTIFY })
            transaction {
                val row = MapRecordsTable.selectAll().where { MapRecordsTable.id eq id }.single()
                assertTrue(row[MapRecordsTable.flagged])
                assertFalse(row[MapRecordsTable.leaderboardPending])
                assertEquals(!valid, row[MapRecordsTable.flagReason] != null)
                assertEquals(r2.putCalls.last().first, row[MapRecordsTable.replayR2Key])
                assertEquals(0L, BestProRecordsTable.selectAll().count())
                assertEquals(0L, GlobalBestTimesTable.selectAll().count())
            }
        }
        assertTrue(r2.deleteCalls.isEmpty())
    }

    private fun replayFor(map: String) = KrpFixtures.compress(steamid, map, checkpoints = 0, gochecks = 0)

    private fun steamidFor(index: Int) = "STEAM_0:0:top$index"

    private fun insertBestPro(playerSteamid: String, map: String, recordId: Uuid) {
        transaction {
            PlayersTable.upsert(PlayersTable.steamid) {
                it[PlayersTable.steamid] = playerSteamid
                it[lastNickname] = playerSteamid
            }
            BestProRecordsTable.insert {
                it[BestProRecordsTable.playerSteamid] = playerSteamid
                it[mapName] = map
                it[BestProRecordsTable.recordId] = recordId
            }
        }
    }

    private fun insertRecord(
        srvId: Int,
        map: String,
        localUid: String,
        leaderboardPending: Boolean = false,
        timeMs: Long = 30_000L,
    ): Uuid {
        val id = uuidV7()
        val pvId = pluginVersionId
        val sid = steamid
        val recordTimeMs = timeMs
        transaction {
            MapsTable.insertIgnore { it[name] = map }
            MapRecordsTable.insert {
                it[MapRecordsTable.id] = id
                it[MapRecordsTable.serverId] = srvId
                it[playerSteamid] = sid
                it[mapName] = map
                it[MapRecordsTable.timeMs] = recordTimeMs
                it[checkpoints] = 0
                it[gochecks] = 0
                it[MapRecordsTable.localUid] = localUid
                it[pluginVersionId] = pvId
                it[MapRecordsTable.leaderboardPending] = leaderboardPending
            }
        }
        return id
    }
}

private class ThrowingR2Client : R2Client(
    config = R2Config("https://fake.r2", "key", "secret", "bucket"),
    client = io.mockk.mockk(relaxed = true),
) {
    override suspend fun put(key: String, bytes: ByteArray) {
        throw RuntimeException("r2 down")
    }
}
