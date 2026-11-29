package kz.global.api.domain.broadcast

import kz.global.api.db.tables.*
import kz.global.api.domain.maps.MapMetadata
import kz.global.api.domain.maps.BspIdentity
import kz.global.api.domain.maps.MapWhitelist
import kz.global.api.ws.GameServerSession
import kz.global.api.ws.MapChangePayload
import kotlinx.coroutines.sync.withLock
import kz.global.api.events.KzEventBus
import kz.global.api.ws.ConnectedServersRegistry
import kz.global.api.ws.DelRecordNotifyPayload
import kz.global.api.ws.MapInfoPayload
import kz.global.api.ws.MsgType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory

class BroadcastService(
    private val registry: ConnectedServersRegistry,
    private val eventBus: KzEventBus,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(ioDispatcher),
) {

    private val log = LoggerFactory.getLogger(BroadcastService::class.java)

    init {
        scope.launch { subscribeToEvents() }
    }

    private suspend fun subscribeToEvents() {
        eventBus.events.collect { event ->
            when (event) {
                is kz.global.api.events.KzEvent.NewWorldRecord -> broadcastNewWr(event.mapName)
                else -> {}
            }
        }
    }

    private suspend fun broadcastNewWr(mapName: String) {
        val sessions = registry.sessionsOnMap(mapName)
        log.info("Broadcasting new WR for '{}' to {} server(s)", mapName, sessions.size)
        sessions.forEach { session ->
            runCatching {
                session.mapSync.withLock {
                    val map = session.mapAnnouncement ?: return@withLock
                    if (map.mapName == mapName && map.bsp != null) {
                        getMapInfo(mapName, map.bsp)?.copy(mapLoad = map.mapLoad)?.let { session.sendJson(MsgType.MAP_INFO, 0, it) }
                    }
                }
            }
                .onFailure { log.warn("Failed to broadcast WR to server {}: {}", session.serverId, it.message) }
        }
    }

    suspend fun broadcastRecordInvalidated(mapName: String, payload: DelRecordNotifyPayload) {
        val sessions = registry.sessionsOnMap(mapName)
        log.info("Broadcasting record invalidation for '{}' to {} server(s)", mapName, sessions.size)
        sessions.forEach { session ->
            runCatching { session.sendJson(MsgType.DEL_RECORD_NOTIFY, 0, payload) }
                .onFailure { log.warn("Failed to broadcast invalidation to server {}: {}", session.serverId, it.message) }
        }
    }

    suspend fun approval(map: MapChangePayload) = MapWhitelist.decision(map.mapName, map.bsp, map.mapLoad)

    suspend fun syncMap(session: GameServerSession, map: MapChangePayload, msgId: Long) {
        val approval = approval(map)
        session.sendJson(MsgType.MAP_APPROVAL, msgId, approval)
        if (approval.generation != null) {
            getMapInfo(map.mapName, map.bsp)?.copy(mapLoad = map.mapLoad)?.let { session.sendJson(MsgType.MAP_INFO, msgId, it) }
        }
    }

    fun mapApprovalChanged(name: String) = scope.launch {
        registry.allSessions().forEach { session ->
            runCatching {
                session.mapSync.withLock {
                    val map = session.mapAnnouncement ?: return@withLock
                    if (map.mapName == name) syncMap(session, map, 0)
                    else session.sendJson(MsgType.MAP_APPROVAL, 0, kz.global.api.domain.maps.MapApproval(name))
                }
            }.onFailure { log.warn("Failed to sync map approval to server {}", session.serverId, it) }
        }
    }

    suspend fun getMapInfo(mapName: String, bsp: BspIdentity? = null): MapInfoPayload? = suspendTransaction {
        val mapRow = MapsTable.selectAll().where { MapsTable.name eq mapName }.singleOrNull()
            ?: return@suspendTransaction null

        if (mapRow[MapsTable.activeBspSha256] == null ||
            (bsp != null && MapWhitelist.generation(mapName, bsp) == null)
        ) return@suspendTransaction null

        val nubWr = fetchWr(mapName, "nub")
        val proWr = fetchWr(mapName, "pro")

        MapInfoPayload(
            mapName = mapName,
            wrNubSteamid = nubWr?.steamid,
            wrNubTimeMs = nubWr?.timeMs,
            wrProSteamid = proWr?.steamid,
            wrProTimeMs = proWr?.timeMs,
            preferredReplayUid = (proWr ?: nubWr)?.replayUid,
            type = MapMetadata.parseMapType(mapRow[MapsTable.type]),
            length = MapMetadata.validateLengthTier(mapRow[MapsTable.lengthTier]),
            difficulty = MapMetadata.validateDifficulty(mapRow[MapsTable.difficulty]),
            bsp = bsp,
        )
    }

    private data class WorldRecord(val steamid: String, val timeMs: Long, val replayUid: String)

    private fun fetchWr(mapName: String, category: String): WorldRecord? {
        return (WorldRecordsTable innerJoin MapRecordsTable)
            .selectAll()
            .where {
                (WorldRecordsTable.mapName eq mapName) and
                (WorldRecordsTable.category eq category) and
                MapRecordsTable.leaderboardEligible()
            }
            .singleOrNull()
            ?.let { row ->
                WorldRecord(
                    row[MapRecordsTable.playerSteamid],
                    row[MapRecordsTable.timeMs],
                    "${row[MapRecordsTable.localUid]}_${row[MapRecordsTable.id]}",
                )
            }
    }

}
