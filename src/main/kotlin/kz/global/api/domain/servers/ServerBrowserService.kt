package kz.global.api.domain.servers

import kz.global.api.db.tables.GameServersTable
import kz.global.api.ws.ConnectedServersRegistry
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.net.URI
import java.net.URISyntaxException

@Serializable
data class OnlineServer(
    val id: Int,
    val name: String,
    val gameAddress: String,
    val currentMap: String,
    val playerCount: Int,
)

/** Accept a bare host and port only. Never resolve a supplied hostname or infer it from the socket. */
fun isGameAddress(value: String): Boolean {
    if (value.length !in 3..259) return false
    val uri = try {
        URI("steam://$value")
    } catch (_: URISyntaxException) {
        return false
    }
    val host = uri.host ?: return false
    return host.length <= 253 && host.split('.').all { it.length in 1..63 } &&
        uri.port in 1..65535 && value == "$host:${uri.port}"
}

class ServerBrowserService(private val registry: ConnectedServersRegistry) {
    suspend fun onlineServers(): List<OnlineServer> {
        // Sockets enter the registry before the plugin completes HELLO.
        val sessions = registry.allSessions().filter { it.pluginVersionId > 0 }.associateBy { it.serverId }
        if (sessions.isEmpty()) return emptyList()

        return suspendTransaction {
            with(GameServersTable) {
                select(id, name, active, gameAddress).where { id inList sessions.keys }.mapNotNull { row ->
                    val session = sessions[row[id]] ?: return@mapNotNull null
                    if (!row[active] || registry.get(session.serverId) !== session) return@mapNotNull null
                    val address = row[gameAddress]?.takeIf(::isGameAddress) ?: return@mapNotNull null
                    val map = session.currentMap.ifBlank { return@mapNotNull null }
                    OnlineServer(session.serverId, row[name], address, map, session.playerCount)
                }
            }
        }
    }
}
