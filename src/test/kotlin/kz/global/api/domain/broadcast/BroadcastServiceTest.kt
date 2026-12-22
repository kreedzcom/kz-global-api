package kz.global.api.domain.broadcast

import kz.global.api.db.tables.*
import kz.global.api.events.KzEvent
import kz.global.api.events.KzEventBus
import kz.global.api.support.TestDatabase
import kz.global.api.support.mockSession
import kz.global.api.util.uuidV7
import kz.global.api.ws.ConnectedServersRegistry
import kz.global.api.ws.MsgType
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.upsert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BroadcastServiceTest {

    private var serverId = 0
    private var pluginVersionId = 0

    @BeforeAll
    fun setupClass() {
        TestDatabase.connect()
    }

    @BeforeEach
    fun setup() {
        TestDatabase.truncateAll()
        transaction {
            serverId = GameServersTable.insert {
                it[name] = "bc-server"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
            pluginVersionId = PluginVersionsTable.insert {
                it[semver] = "1.0.0"
                it[checksumLinux] = ByteArray(16)
                it[checksumWindows] = ByteArray(16)
            }[PluginVersionsTable.id]
        }
    }

    // ─── getMapInfo ──────────────────────────────────────────────────────────

    @Test
    fun `getMapInfo returns null for unknown map`() = runTest {
        val service = service()

        val result = service.getMapInfo("kz_unknown")

        assertNull(result)
    }

    @Test
    fun `getMapInfo returns payload with null global best times when map exists but has no records`() = runTest {
        transaction { MapsTable.insertIgnore { it[name] = "kz_empty" } }
        val service = service()

        val result = service.getMapInfo("kz_empty")

        assertNotNull(result)
        assertEquals("kz_empty", result.mapName)
        assertNull(result.globalBestNubSteamid)
        assertNull(result.globalBestNubTimeMs)
        assertNull(result.globalBestProSteamid)
        assertNull(result.globalBestProTimeMs)
        assertNull(result.type)
        assertNull(result.length)
        assertNull(result.difficulty)
    }

    @Test
    fun `getMapInfo includes map metadata when set on map row`() = runTest {
        transaction {
            MapsTable.insertIgnore {
                it[name] = "bkz_goldbhop"
                it[type] = "bhop"
                it[lengthTier] = 0
                it[difficulty] = 0
            }
        }
        val service = service()

        val result = service.getMapInfo("bkz_goldbhop")

        assertNotNull(result)
        assertEquals(0, result.type)
        assertEquals(0, result.length)
        assertEquals(0, result.difficulty)
    }

    @Test
    fun `getMapInfo returns correct nub global best time data`() = runTest {
        val recordId = insertRecord("kz_global_bests", "STEAM_0:0:1", 30_000L, 10, 2)
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_global_bests"
                it[category] = "nub"
                it[GlobalBestTimesTable.recordId] = recordId
            }
        }
        val service = service()

        val result = service.getMapInfo("kz_global_bests")

        assertNotNull(result)
        assertEquals("STEAM_0:0:1", result.globalBestNubSteamid)
        assertEquals(30_000L, result.globalBestNubTimeMs)
        assertNull(result.globalBestProSteamid)
    }

    @Test
    fun `getMapInfo returns correct pro global best time data`() = runTest {
        val recordId = insertRecord("kz_pro", "STEAM_0:0:2", 25_000L, 0, 0)
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_pro"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = recordId
            }
        }
        val service = service()

        val result = service.getMapInfo("kz_pro")

        assertNotNull(result)
        assertNull(result.globalBestNubSteamid)
        assertEquals("STEAM_0:0:2", result.globalBestProSteamid)
        assertEquals(25_000L, result.globalBestProTimeMs)
    }

    @Test
    fun `getMapInfo returns both Nub and Pro global best times`() = runTest {
        val nubId = insertRecord("kz_both", "STEAM_0:0:1", 35_000L, 10, 3)
        val proId = insertRecord("kz_both", "STEAM_0:0:2", 28_000L, 0, 0, "uid-pro")
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_both"
                it[category] = "nub"
                it[GlobalBestTimesTable.recordId] = nubId
            }
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_both"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = proId
            }
        }
        val service = service()

        val result = service.getMapInfo("kz_both")

        assertNotNull(result)
        assertEquals("STEAM_0:0:1", result.globalBestNubSteamid)
        assertEquals(35_000L, result.globalBestNubTimeMs)
        assertEquals("STEAM_0:0:2", result.globalBestProSteamid)
        assertEquals(28_000L, result.globalBestProTimeMs)
    }

    // ─── global best time broadcast ────────────────────────────────────────────────────────
    // A separate CoroutineScope on Dispatchers.Unconfined is used for BroadcastService so
    // that the long-lived subscribeToEvents coroutine doesn't keep the test runner alive.
    // runBlocking is used here (not runTest) because suspendTransaction dispatches on real
    // Dispatchers.IO threads that are not controlled by the test scheduler. Global best time broadcast
    // tests use withTimeout + polling so CI does not flake on slow Default-pool scheduling.

    @Test
    fun `NewGlobalBestTime event triggers MAP_INFO to sessions on that map`() {
        val recordId = insertRecord("kz_bc", "STEAM_0:0:99", 20_000L, 0, 0)
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_bc"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = recordId
            }
        }

        val registry = ConnectedServersRegistry()
        val (session1, sent1) = mockSession(1)
        val (session2, sent2) = mockSession(2)
        session1.currentMap = "kz_bc"
        session2.currentMap = "kz_other"

        val serviceScope = CoroutineScope(Dispatchers.Unconfined + Job())
        val bus = KzEventBus()
        BroadcastService(registry, bus, scope = serviceScope)

        runBlocking {
            registry.register(session1)
            registry.register(session2)
            bus.emit(KzEvent.NewGlobalBestTime(recordId, "STEAM_0:0:99", "kz_bc", 20_000L, "pro"))
            withTimeout(5_000.milliseconds) {
                while (sent1().none { it.msgType == MsgType.MAP_INFO }) {
                    delay(10.milliseconds)
                }
            }
        }

        serviceScope.cancel()

        assertEquals(1, sent1().count { it.msgType == MsgType.MAP_INFO }, "session on map should receive MAP_INFO")
        assertEquals(0, sent2().count { it.msgType == MsgType.MAP_INFO }, "session on other map should not receive MAP_INFO")
    }

    @Test
    fun `a failed map lookup does not stop future global best time broadcasts`() = runBlocking {
        val map = "kz_recover"
        val id = insertRecord(map, "STEAM_0:0:99", 20_000L, 0, 0)
        val registry = ConnectedServersRegistry()
        val (session, sent) = mockSession(7)
        session.currentMap = map
        registry.register(session)
        val bus = KzEventBus()
        val event = KzEvent.NewGlobalBestTime(id, "STEAM_0:0:99", map, 20_000L, "pro")
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(Dispatchers.Unconfined + Job() + CoroutineExceptionHandler { _, e -> uncaught += e })
        BroadcastService(registry, bus, scope = scope)
        try {
            // Make the lookup fail for one event in the in-memory H2 database only.
            transaction(TestDatabase.database) { exec("ALTER TABLE global_best_time RENAME TO unavailable_global_best") }
            try {
                bus.emit(event)
            } finally {
                transaction(TestDatabase.database) { exec("ALTER TABLE unavailable_global_best RENAME TO global_best_time") }
            }
            assertTrue(sent().isEmpty())
            bus.emit(event)
            assertEquals(1, sent().count { it.msgType == MsgType.MAP_INFO })
            assertTrue(uncaught.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `NewGlobalBestTime event does nothing when no sessions are on that map`() {
        val recordId = insertRecord("kz_empty_map", "STEAM_0:0:99", 20_000L, 0, 0)
        transaction {
            GlobalBestTimesTable.insert {
                it[mapName] = "kz_empty_map"
                it[category] = "pro"
                it[GlobalBestTimesTable.recordId] = recordId
            }
        }

        val serviceScope = CoroutineScope(Dispatchers.Unconfined + Job())
        val bus = KzEventBus()
        BroadcastService(ConnectedServersRegistry(), bus, scope = serviceScope)

        runBlocking {
            bus.emit(KzEvent.NewGlobalBestTime(recordId, "STEAM_0:0:99", "kz_empty_map", 20_000L, "pro"))
            delay(50.milliseconds)
        }

        serviceScope.cancel()
    }

    @Test
    fun `broadcastRecordInvalidated sends DEL_RECORD_NOTIFY to sessions on map only`() = runTest {
        val registry = ConnectedServersRegistry()
        val (session1, sent1) = mockSession(1)
        val (session2, sent2) = mockSession(2)
        session1.currentMap = "kz_del"
        session2.currentMap = "kz_other"
        registry.register(session1)
        registry.register(session2)

        val service = BroadcastService(registry, KzEventBus(), Dispatchers.Unconfined, CoroutineScope(Dispatchers.Unconfined + Job()))
        val payload = kz.global.api.ws.DelRecordNotifyPayload(
            recordId = uuidV7().toString(),
            mapName = "kz_del",
            localUid = "0_00020000_steam_abc",
        )

        service.broadcastRecordInvalidated("kz_del", payload)

        assertEquals(1, sent1().count { it.msgType == MsgType.DEL_RECORD_NOTIFY })
        assertEquals(0, sent2().count { it.msgType == MsgType.DEL_RECORD_NOTIFY })
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private fun service() =
        BroadcastService(ConnectedServersRegistry(), KzEventBus(), scope = CoroutineScope(Dispatchers.Default + Job()))

    private fun insertRecord(
        map: String,
        steamid: String,
        timeMs: Long,
        checkpoints: Int,
        gochecks: Int,
        localUid: String = "uid-${map}-${steamid}",
    ): kotlin.uuid.Uuid {
        val id = uuidV7()
        val srvId = serverId
        val pvId = pluginVersionId
        transaction {
            MapsTable.insertIgnore { it[name] = map }
            val sid = steamid
            PlayersTable.upsert(PlayersTable.steamid) {
                it[PlayersTable.steamid] = sid
                it[lastNickname] = "Player"
            }
            MapRecordsTable.insert {
                it[MapRecordsTable.id] = id
                it[MapRecordsTable.serverId] = srvId
                it[playerSteamid] = sid
                it[mapName] = map
                it[MapRecordsTable.timeMs] = timeMs
                it[MapRecordsTable.checkpoints] = checkpoints
                it[MapRecordsTable.gochecks] = gochecks
                it[MapRecordsTable.localUid] = localUid
                it[MapRecordsTable.pluginVersionId] = pvId
            }
        }
        return id
    }
}
