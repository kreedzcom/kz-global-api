package kz.global.api.ws.handlers

import kz.global.api.domain.broadcast.BroadcastService
import kz.global.api.security.WsPayloadValidator
import kz.global.api.ws.*
import kotlinx.serialization.json.Json
import kotlinx.coroutines.sync.withLock
import kz.global.api.domain.maps.MapWhitelist
import org.slf4j.LoggerFactory

class MapChangeHandler(private val broadcastService: BroadcastService) {

    private val log = LoggerFactory.getLogger(MapChangeHandler::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun handle(session: GameServerSession, envelope: WsEnvelope) {
        val payload = json.decodeFromJsonElement(MapChangePayload.serializer(), envelope.data)

        WsPayloadValidator.validateMapName(payload.mapName)?.let {
            session.sendError(envelope.msgId, it)
            return
        }

        session.mapSync.withLock {
            session.mapAnnouncement = payload
            session.currentMap = payload.mapName
            log.info("Server {} changed map to: {}", session.serverId, payload.mapName)
            broadcastService.syncMap(session, payload, envelope.msgId)
        }
    }

    suspend fun checkApproval(session: GameServerSession, envelope: WsEnvelope) {
        if (session.pluginVersionId <= 0) return
        val payload = json.decodeFromJsonElement(MapChangePayload.serializer(), envelope.data)
        if (!MapWhitelist.validName(payload.mapName) || payload.bsp?.valid() != true) {
            session.sendError(envelope.msgId, "Invalid map identity")
            return
        }
        session.mapSync.withLock {
            session.sendJson(MsgType.MAP_APPROVAL, envelope.msgId, broadcastService.approval(payload.copy(mapLoad = null)))
        }
    }

}
