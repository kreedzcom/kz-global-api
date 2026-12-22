package kz.global.api.domain.broadcast

import kz.global.api.db.tables.*
import kz.global.api.domain.maps.MapMetadata
import kz.global.api.events.KzEventBus
import kz.global.api.ws.ConnectedServersRegistry
import kz.global.api.ws.DelRecordNotifyPayload
import kz.global.api.ws.MapInfoPayload
import kz.global.api.ws.MsgType
import kotlinx.coroutines.CancellationException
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
    scope: CoroutineScope = CoroutineScope(ioDispatcher),
) {

    private val log = LoggerFactory.getLogger(BroadcastService::class.java)

    init {
        scope.launch { subscribeToEvents() }
    }

    private suspend fun subscribeToEvents() {
        eventBus.events.collect { event ->
            if (event !is kz.global.api.events.KzEvent.NewGlobalBestTime) return@collect
            try {
                broadcastMapInfo(event.mapName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Failed to broadcast global best time for {}", event.mapName, e)
            }
        }
    }

    suspend fun broadcastMapInfo(mapName: String) {
        val mapInfo = getMapInfo(mapName) ?: return
        val sessions = registry.sessionsOnMap(mapName)
        log.info("Broadcasting map info for '{}' to {} server(s)", mapName, sessions.size)
        sessions.forEach { session ->
            runCatching { session.sendJson(MsgType.MAP_INFO, 0, mapInfo) }
                .onFailure { log.warn("Failed to broadcast global best time to server {}: {}", session.serverId, it.message) }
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

    suspend fun getMapInfo(mapName: String): MapInfoPayload? = suspendTransaction() {
        val mapRow = MapsTable.selectAll().where { MapsTable.name eq mapName }.singleOrNull()
            ?: return@suspendTransaction null

        val nubGlobalBest = fetchGlobalBest(mapName, "nub")
        val proGlobalBest = fetchGlobalBest(mapName, "pro")

        MapInfoPayload(
            mapName = mapName,
            globalBestNubSteamid = nubGlobalBest?.first,
            globalBestNubTimeMs = nubGlobalBest?.second,
            globalBestProSteamid = proGlobalBest?.first,
            globalBestProTimeMs = proGlobalBest?.second,
            type = MapMetadata.parseMapType(mapRow[MapsTable.type]),
            length = MapMetadata.validateLengthTier(mapRow[MapsTable.lengthTier]),
            difficulty = MapMetadata.validateDifficulty(mapRow[MapsTable.difficulty]),
        )
    }

    private fun fetchGlobalBest(mapName: String, category: String): Pair<String, Long>? {
        return (GlobalBestTimesTable innerJoin MapRecordsTable)
            .selectAll()
            .where {
                (GlobalBestTimesTable.mapName eq mapName) and
                (GlobalBestTimesTable.category eq category) and
                MapRecordsTable.leaderboardEligible()
            }
            .singleOrNull()
            ?.let { row ->
                row[MapRecordsTable.playerSteamid] to row[MapRecordsTable.timeMs]
            }
    }

}
