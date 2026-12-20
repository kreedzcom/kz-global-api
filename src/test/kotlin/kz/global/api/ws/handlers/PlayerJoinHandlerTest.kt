package kz.global.api.ws.handlers

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kz.global.api.db.tables.PlayersTable
import org.jetbrains.exposed.v1.jdbc.insert
import kz.global.api.domain.players.PlayerBanService
import kz.global.api.events.AuditLogger
import kz.global.api.metrics.KzMetrics
import kz.global.api.support.TestDatabase
import kz.global.api.support.mockSession
import kz.global.api.ws.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import kotlin.test.*

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlayerJoinHandlerTest {

    private lateinit var meterRegistry: SimpleMeterRegistry
    private lateinit var servers: ConnectedServersRegistry
    private lateinit var bans: PlayerBanService
    private lateinit var metrics: KzMetrics
    private lateinit var handler: PlayerJoinHandler

    @BeforeAll
    fun setupClass() {
        TestDatabase.connect()
    }

    @BeforeEach
    fun clean() {
        TestDatabase.truncateAll()
        meterRegistry = SimpleMeterRegistry()
        servers = ConnectedServersRegistry()
        metrics = KzMetrics(meterRegistry, servers)
        bans = PlayerBanService(AuditLogger())
        handler = PlayerJoinHandler(bans, metrics)
    }

    private fun envelope(payload: PlayerJoinPayload, msgId: Long = 0L) = WsEnvelope(
        msgType = MsgType.PLAYER_JOIN,
        msgId = msgId,
        data = Json.encodeToJsonElement(payload),
    )

    @Test
    fun `handle upserts player into the database`() = runTest {
        val (session, _) = mockSession()

        handler.handle(session, envelope(PlayerJoinPayload("STEAM_0:0:1", "SpeedRunner")))

        val player = transaction {
            PlayersTable.selectAll()
                .where { PlayersTable.steamid eq "STEAM_0:0:1" }
                .singleOrNull()
        }
        assertNotNull(player)
        assertEquals("SpeedRunner", player[PlayersTable.lastNickname])
    }

    @Test
    fun `handle ignores ip_address on join`() = runTest {
        val (session, _) = mockSession()
        val env = WsEnvelope(
            msgType = MsgType.PLAYER_JOIN,
            data = buildJsonObject {
                put("steamid", "STEAM_0:0:7")
                put("nickname", "LegacyPlugin")
                put("ip_address", "198.51.100.10")
            },
        )

        handler.handle(session, env)

        val player = transaction {
            PlayersTable.selectAll()
                .where { PlayersTable.steamid eq "STEAM_0:0:7" }
                .singleOrNull()
        }
        assertNotNull(player)
        assertEquals("LegacyPlugin", player[PlayersTable.lastNickname])
    }

    @Test
    fun `duplicate joins refresh the nickname and acknowledge each message but count one join`() = runTest {
        val (session, sent) = mockSession()
        val original = PlayerJoinPayload("STEAM_0:0:2", "OldName")
        handler.handle(session, envelope(original, msgId = 1))

        handler.handle(session, envelope(original, msgId = 2))
        handler.handle(session, envelope(original.copy(nickname = "NewName"), msgId = 3))

        val player = transaction {
            PlayersTable.selectAll().where { PlayersTable.steamid eq "STEAM_0:0:2" }.single()
        }
        assertEquals("NewName", player[PlayersTable.lastNickname])
        assertEquals(listOf(ConnectedPlayer(original.steamid, "NewName")), session.players())
        assertEquals(1, session.playerCount)
        assertEquals(listOf(1L, 2L, 3L), sent().map { it.msgId })
        assertTrue(sent().all { it.msgType == MsgType.PLAYER_JOIN })
        assertTrue(sent().none { it.data.jsonObject["is_banned"]!!.jsonPrimitive.boolean })
        assertEquals(1.0, meterRegistry.counter("kz_player_joins_total", "server_id", "1", "banned", "false").count())
    }

    @Test
    fun `a real rejoin after repeated leaves is counted and refreshes the server gauge`() = runTest {
        val leave = PlayerLeaveHandler(metrics)
        val (session, _) = mockSession(serverId = 7)
        servers.register(session)
        val player = PlayerJoinPayload("STEAM_0:1:42", "Runner")
        val left = WsEnvelope(MsgType.PLAYER_LEAVE, data = Json.encodeToJsonElement(PlayerLeavePayload(player.steamid)))
        handler.handle(session, envelope(player))

        repeat(11) { leave.handle(session, left) }
        handler.handle(session, envelope(player))

        assertEquals(1, session.playerCount)
        assertEquals(2.0, meterRegistry.counter("kz_player_joins_total", "server_id", "7", "banned", "false").count())
        assertEquals(1.0, meterRegistry.counter("kz_player_leaves_total", "server_id", "7").count())
        assertEquals(1.0, meterRegistry.get("kz_connected_players_by_server").tag("server_id", "7").gauge().value())
    }

    @Test
    fun `a join refresh rechecks bans and removes a newly banned player only once`() = runTest {
        val (session, sent) = mockSession()
        val player = PlayerJoinPayload("STEAM_0:0:8", "Runner")
        handler.handle(session, envelope(player))
        bans.setBanned(player.steamid, true)

        repeat(2) { handler.handle(session, envelope(player)) }

        assertEquals(0, session.playerCount)
        assertEquals(listOf(false, true, true), sent().map { it.data.jsonObject["is_banned"]!!.jsonPrimitive.boolean })
        assertEquals(1.0, meterRegistry.counter("kz_player_leaves_total", "server_id", "1").count())
        assertEquals(2.0, meterRegistry.counter("kz_player_joins_total", "server_id", "1", "banned", "true").count())
    }

    @Test
    fun `handle adds player to session`() = runTest {
        val (session, _) = mockSession()

        handler.handle(session, envelope(PlayerJoinPayload("STEAM_0:0:3", "Tester")))

        val players = session.players()
        assertEquals(1, players.size)
        assertEquals("STEAM_0:0:3", players.single().steamid)
    }

    @Test
    fun `handle sends PLAYER_JOIN ack with is_banned false`() = runTest {
        val (session, sent) = mockSession()

        handler.handle(session, envelope(PlayerJoinPayload("STEAM_0:0:4", "Tester"), msgId = 5L))

        val frames = sent()
        assertEquals(1, frames.size)
        val frame = frames.single()
        assertEquals(MsgType.PLAYER_JOIN, frame.msgType)
        assertEquals(5L, frame.msgId)
        assertEquals("STEAM_0:0:4", frame.data.jsonObject["steamid"]!!.jsonPrimitive.content)
        assertFalse(frame.data.jsonObject["is_banned"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `handle does not add banned player to session`() = runTest {
        transaction {
            PlayersTable.insert {
                it[steamid] = "STEAM_0:0:99"
                it[lastNickname] = "Banned"
                it[isBanned] = true
            }
        }
        val (session, sent) = mockSession()

        handler.handle(session, envelope(PlayerJoinPayload("STEAM_0:0:99", "Banned")))

        assertTrue(session.players().isEmpty())
        assertTrue(sent().single().data.jsonObject["is_banned"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `handle increments player join metric`() = runTest {
        val (session, _) = mockSession()

        handler.handle(session, envelope(PlayerJoinPayload("STEAM_0:0:5", "Tester")))

        assertEquals(
            1.0,
            meterRegistry.counter(
                "kz_player_joins_total",
                "server_id",
                session.serverId.toString(),
                "banned",
                "false",
            ).count(),
        )
    }
}
