package kz.global.api.api

import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kz.global.api.db.tables.GameServersTable
import kz.global.api.domain.servers.ServerBrowserService
import kz.global.api.domain.servers.isGameAddress
import kz.global.api.events.AuditLogger
import kz.global.api.security.AdminActor
import kz.global.api.util.toHex
import kz.global.api.ws.ConnectedServersRegistry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.koin.ktor.ext.inject
import java.security.SecureRandom

@Serializable
data class CreateServerRequest(
    val name: String,
    @SerialName("allowed_ips") val allowedIps: String? = null,
    @SerialName("game_address") val gameAddress: String? = null,
)

@Serializable
data class PatchServerRequest(
    @SerialName("allowed_ips") val allowedIps: String? = null,
    @SerialName("game_address") val gameAddress: String? = null,
)

@Serializable
data class CreateServerResponse(val id: Int, val name: String, val accessKey: String)

@Serializable
data class ServerListEntry(
    val id: Int,
    val name: String,
    val active: Boolean,
    val lastConnectedAt: String?,
    val gameAddress: String?,
)

@Serializable
data class ConnectedServerEntry(
    @SerialName("server_id") val serverId: Int,
    @SerialName("current_map") val currentMap: String?,
)

fun Route.serversRoute() {
    val registry by inject<ConnectedServersRegistry>()
    val browser by inject<ServerBrowserService>()
    val auditLogger by inject<AuditLogger>()

    route("/admin/servers") {
        authenticate("admin") {
            get {
                val servers = suspendTransaction {
                    GameServersTable.selectAll().map { row ->
                        ServerListEntry(
                            id = row[GameServersTable.id],
                            name = row[GameServersTable.name],
                            active = row[GameServersTable.active],
                            lastConnectedAt = row[GameServersTable.lastConnectedAt]?.toString(),
                            gameAddress = row[GameServersTable.gameAddress],
                        )
                    }
                }
                call.respond(servers)
            }

            get("/online") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(browser.onlineServers())
            }

            get("/connected") {
                val connected = registry.allSessions().map { session ->
                    ConnectedServerEntry(
                        serverId = session.serverId,
                        currentMap = session.currentMap.ifBlank { null },
                    )
                }
                call.respond(connected)
            }

            post {
                val req = call.receive<CreateServerRequest>()
                val address = req.gameAddress?.trim()?.ifEmpty { null }
                if (address != null && !isGameAddress(address)) {
                    return@post call.respond(HttpStatusCode.BadRequest, "Expected game address in host:port format")
                }
                val actor = AdminActor.fromCall(call)
                val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }

                val serverId = suspendTransaction() {
                    GameServersTable.insert {
                        it[name] = req.name
                        it[accessKey] = keyBytes
                        it[allowedIps] = req.allowedIps
                        it[gameAddress] = address
                    }[GameServersTable.id]
                }

                auditLogger.log(
                    "SERVER_CREATED",
                    serverId,
                    AdminActor.withActor(
                        buildJsonObject {
                            put("name", req.name)
                            if (address != null) put("game_address", address)
                        },
                        actor,
                    ),
                )

                call.respond(HttpStatusCode.Created, CreateServerResponse(
                    id = serverId,
                    name = req.name,
                    accessKey = keyBytes.toHex(),
                ))
            }

            patch("/{id}") {
                val serverId = call.parameters["id"]?.toIntOrNull()
                    ?: return@patch call.respond(HttpStatusCode.BadRequest, "Invalid id")

                val req = call.receive<PatchServerRequest>()
                if (req.allowedIps == null && req.gameAddress == null) {
                    return@patch call.respond(HttpStatusCode.BadRequest, "No fields to update")
                }
                val address = req.gameAddress?.trim()?.ifEmpty { null }
                if (address != null && !isGameAddress(address)) {
                    return@patch call.respond(HttpStatusCode.BadRequest, "Expected game address in host:port format")
                }

                val actor = AdminActor.fromCall(call)

                val updated = suspendTransaction {
                    GameServersTable.update({ GameServersTable.id eq serverId }) {
                        if (req.allowedIps != null) it[allowedIps] = req.allowedIps
                        if (req.gameAddress != null) it[gameAddress] = address
                    }
                }
                if (updated == 0) return@patch call.respond(HttpStatusCode.NotFound)

                auditLogger.log(
                    "SERVER_PATCHED",
                    serverId,
                    AdminActor.withActor(
                        buildJsonObject {
                            if (req.allowedIps != null) put("allowed_ips", req.allowedIps)
                            if (req.gameAddress != null) put("game_address", address)
                        },
                        actor,
                    ),
                )

                call.respond(HttpStatusCode.NoContent)
            }

            delete("/{id}") {
                val serverId = call.parameters["id"]?.toIntOrNull()
                    ?: return@delete call.respond(HttpStatusCode.BadRequest, "Invalid id")

                val actor = AdminActor.fromCall(call)

                val updated = suspendTransaction {
                    GameServersTable.update({ GameServersTable.id eq serverId }) {
                        it[active] = false
                    }
                }
                if (updated == 0) return@delete call.respond(HttpStatusCode.NotFound)
                registry.revoke(serverId)

                auditLogger.log(
                    "SERVER_DEACTIVATED",
                    serverId,
                    AdminActor.withActor(buildJsonObject {}, actor),
                )

                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
