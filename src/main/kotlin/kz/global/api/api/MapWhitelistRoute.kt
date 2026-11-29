package kz.global.api.api

import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kz.global.api.domain.broadcast.BroadcastService
import kz.global.api.domain.maps.BspIdentity
import kz.global.api.domain.maps.MapWhitelist
import kz.global.api.security.AdminActor
import org.koin.ktor.ext.inject

fun Route.mapWhitelistRoute() {
    val broadcast by inject<BroadcastService>()
    authenticate("admin") {
        route("/admin/map-whitelist") {
            get { call.respond(MapWhitelist.list()) }
            put("/{mapName}") {
                val name = call.parameters["mapName"].orEmpty()
                val bsp = try {
                    call.receive<BspIdentity>()
                } catch (_: io.ktor.server.plugins.BadRequestException) {
                    return@put call.respond(HttpStatusCode.BadRequest, "Invalid BSP checksums")
                }
                if (!MapWhitelist.validName(name) || !bsp.valid()) {
                    return@put call.respond(HttpStatusCode.BadRequest, "Invalid map name or BSP checksums")
                }
                when (MapWhitelist.change(name, bsp, AdminActor.fromCall(call))) {
                    MapWhitelist.Change.CHECKSUM_CONFLICT ->
                        return@put call.respond(HttpStatusCode.Conflict, "CRC32 differs from the stored BSP")
                    MapWhitelist.Change.UPDATED -> broadcast.mapApprovalChanged(name)
                    MapWhitelist.Change.UNCHANGED -> Unit
                }
                call.respond(HttpStatusCode.NoContent)
            }
            delete("/{mapName}") {
                val name = call.parameters["mapName"].orEmpty()
                if (!MapWhitelist.validName(name)) {
                    return@delete call.respond(HttpStatusCode.BadRequest, "Invalid map name")
                }
                if (MapWhitelist.change(name, null, AdminActor.fromCall(call)) == MapWhitelist.Change.UPDATED) {
                    broadcast.mapApprovalChanged(name)
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
