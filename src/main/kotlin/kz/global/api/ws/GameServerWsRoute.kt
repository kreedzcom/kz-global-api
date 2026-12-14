package kz.global.api.ws

import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kz.global.api.auth.SessionAccess
import kz.global.api.auth.sessionAccess
import kotlin.time.Duration
import kz.global.api.auth.resolveGameServerToken
import kz.global.api.metrics.KzMetrics
import kz.global.api.security.WsRateLimiters
import kz.global.api.util.gameServerIp
import java.net.InetAddress
import kz.global.api.ws.handlers.*
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import org.koin.ktor.ext.inject
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("GameServerWsRoute")
private val json = Json { ignoreUnknownKeys = true }
private val msgIdFallbackRegex = """"msg_id"\s*:\s*(\d+)""".toRegex()

private fun extractMsgIdFallback(text: String) =
    msgIdFallbackRegex.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

fun Routing.gameServerWsRoute(trustedProxies: Set<InetAddress>, accessCheckInterval: Duration = 5.seconds) {
    val registry by inject<ConnectedServersRegistry>()
    val metrics by inject<KzMetrics>()
    val rateLimiters by inject<WsRateLimiters>()
    val helloHandler by inject<HelloHandler>()
    val mapChangeHandler by inject<MapChangeHandler>()
    val playerJoinHandler by inject<PlayerJoinHandler>()
    val playerLeaveHandler by inject<PlayerLeaveHandler>()
    val mapInfoHandler by inject<MapInfoHandler>()
    val courseTopHandler by inject<CourseTopHandler>()
    val playerRecordsHandler by inject<PlayerRecordsHandler>()
    val addRecordHandler by inject<AddRecordHandler>()
    val getReplayHandler by inject<GetReplayHandler>()
    val replayChunkHandler by inject<ReplayChunkHandler>()

    webSocket("/ws/game") {
        val gameServerIp = call.gameServerIp(trustedProxies)

        if (!rateLimiters.wsUpgradeByIp.tryAcquire(gameServerIp)) {
            metrics.authFailures.increment()
            // 1013 (Try Again Later) keeps cs16kz reconnecting after the window resets.
            close(CloseReason(1013, "Rate limit exceeded"))
            return@webSocket
        }

        val token = call.request.headers["Authorization"]
            ?.removePrefix("Bearer ")?.trim()

        if (token == null) {
            metrics.authFailures.increment()
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Missing Authorization header"))
            return@webSocket
        }

        val serverId = resolveGameServerToken(token, gameServerIp)
        if (serverId == null) {
            metrics.authFailures.increment()
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid or inactive token"))
            return@webSocket
        }

        if (registry.isDraining()) {
            close(CloseReason(CloseReason.Codes.GOING_AWAY, "Server draining"))
            return@webSocket
        }

        val session = GameServerSession(serverId, this)
        if (!registry.register(session)) {
            close(CloseReason(CloseReason.Codes.GOING_AWAY, "Session unavailable"))
            return@webSocket
        }

        val revocationCheck = launch {
            while (true) {
                delay(accessCheckInterval)
                val access = try {
                    sessionAccess(serverId, gameServerIp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Could not check revocation for server {}", serverId, e)
                    continue
                }
                when (access) {
                    SessionAccess.ALLOWED -> continue
                    SessionAccess.INACTIVE -> registry.revoke(serverId)
                    SessionAccess.IP_DENIED -> session.socket.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Peer no longer allowed"))
                }
                break
            }
        }
        try {
            incoming.consumeEach { frame ->
                if (registry.get(serverId) !== session) return@webSocket
                when (frame) {
                    is Frame.Text -> {
                        val text = frame.readText()
                        val envelope = runCatching { json.decodeFromString<WsEnvelope>(text) }.getOrNull()

                        if (envelope == null) {
                            log.warn("Server {}: failed to parse envelope", serverId)
                            session.sendError(extractMsgIdFallback(text), "Invalid message format")
                            return@consumeEach
                        }

                        runCatching {
                            when (envelope.msgType) {
                                MsgType.HELLO -> helloHandler.handle(session, envelope)
                                MsgType.MAP_CHANGE -> mapChangeHandler.handle(session, envelope)
                                MsgType.PLAYER_JOIN -> playerJoinHandler.handle(session, envelope)
                                MsgType.PLAYER_LEAVE -> playerLeaveHandler.handle(session, envelope)
                                MsgType.WANT_MAP_INFO -> mapInfoHandler.handle(session, envelope)
                                MsgType.WANT_COURSE_TOP -> courseTopHandler.handle(session, envelope)
                                MsgType.WANT_PLAYER_RECORDS -> playerRecordsHandler.handle(session, envelope)
                                MsgType.ADD_RECORD -> addRecordHandler.handle(session, envelope)
                                MsgType.GET_REPLAY -> getReplayHandler.handle(session, envelope)
                                else -> session.sendError(envelope.msgId, "Unknown msg_type: ${envelope.msgType}")
                            }
                        }.onFailure { e ->
                            log.warn("Server {}: failed to handle message type {} ({})", serverId, envelope.msgType, e.javaClass.simpleName)
                            if (envelope.msgType == MsgType.ADD_RECORD) {
                                session.sendError(envelope.msgId, "Record submission temporarily unavailable", retryable = true)
                            } else {
                                session.sendError(envelope.msgId, "Invalid message format")
                            }
                        }
                    }
                    is Frame.Binary -> {
                        runCatching { replayChunkHandler.handle(session, frame.readBytes()) }
                            .onFailure { e ->
                                log.warn("Server {}: failed to handle replay chunk: {}", serverId, e.message)
                            }
                    }
                    is Frame.Ping -> send(Frame.Pong(frame.buffer))
                    else -> {}
                }
            }
        } finally {
            revocationCheck.cancel()
            registry.unregister(session)
        }
    }
}
