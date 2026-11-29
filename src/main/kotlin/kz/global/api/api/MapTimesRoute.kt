package kz.global.api.api

import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kz.global.api.db.tables.MapRevisionsTable
import kz.global.api.db.tables.MapsTable
import kz.global.api.domain.maps.MapWhitelist
import kz.global.api.security.AdminActor
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction

@Serializable
data class MapMinimumTimeEntry(
    @SerialName("map_name") val mapName: String,
    @SerialName("min_time_ms") val minTimeMs: Long,
    @SerialName("updated_by") val updatedBy: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class SetMapMinimumTimeRequest(
    @SerialName("min_time_ms") val minTimeMs: Long,
)

private suspend fun updateMinimumTime(name: String, time: Long?, actor: String?) = suspendTransaction {
    if (!MapWhitelist.lockMap(name)) return@suspendTransaction false
    val sha = MapWhitelist.active(name)?.get(MapsTable.activeBspSha256) ?: return@suspendTransaction false
    MapRevisionsTable.update({
        (MapRevisionsTable.mapName eq name) and (MapRevisionsTable.sha256 eq sha)
    }) {
        it[minTimeMs] = time
        it[minTimeUpdatedBy] = time?.let { actor ?: "admin" }
        it[minTimeUpdatedAt] = time?.let { kotlin.time.Clock.System.now() }
    } == 1
}

fun Route.mapTimesRoute() {
    route("/admin/map-times") {
        authenticate("admin") {
            get {
                val entries = suspendTransaction {
                    (MapRevisionsTable innerJoin MapsTable).selectAll().where {
                        (MapRevisionsTable.sha256 eq MapsTable.activeBspSha256) and MapRevisionsTable.minTimeMs.isNotNull()
                    }.map { row ->
                        MapMinimumTimeEntry(
                            mapName = row[MapRevisionsTable.mapName],
                            minTimeMs = checkNotNull(row[MapRevisionsTable.minTimeMs]),
                            updatedBy = row[MapRevisionsTable.minTimeUpdatedBy].orEmpty(),
                            updatedAt = row[MapRevisionsTable.minTimeUpdatedAt]?.toString().orEmpty(),
                        )
                    }
                }
                call.respond(entries)
            }

            put("/{mapName}") {
                val mapName = call.parameters["mapName"]
                    ?: return@put call.respond(HttpStatusCode.BadRequest, "Missing mapName")

                val req = call.receive<SetMapMinimumTimeRequest>()

                if (!MapWhitelist.validName(mapName) || req.minTimeMs <= 0) {
                    return@put call.respond(HttpStatusCode.BadRequest, "Invalid map name or minimum time")
                }
                val updated = updateMinimumTime(mapName, req.minTimeMs, AdminActor.fromCall(call))
                call.respond(if (updated) HttpStatusCode.NoContent else HttpStatusCode.NotFound)
            }

            delete("/{mapName}") {
                val mapName = call.parameters["mapName"]
                    ?: return@delete call.respond(HttpStatusCode.BadRequest, "Missing mapName")

                if (!MapWhitelist.validName(mapName)) return@delete call.respond(HttpStatusCode.BadRequest)
                updateMinimumTime(mapName, null, null)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
