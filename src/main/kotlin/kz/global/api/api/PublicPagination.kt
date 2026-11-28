package kz.global.api.api

import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kz.global.api.security.WsPayloadValidator
import java.util.Base64

internal enum class PublicResource { MAPS, WORLD_RECORDS, LEADERBOARD, REPLAY }

internal class InvalidPublicQuery(message: String) : RuntimeException(message)

internal data class PublicQuery(
    val resource: PublicResource,
    val map: String?,
    val category: String?,
    val limit: Int,
    val after: List<String>,
) {
    private val scope get() = listOf(resource.name, map.orEmpty(), category.orEmpty())

    fun cursor(keys: List<String>): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(Json.encodeToString(scope + keys).toByteArray(Charsets.UTF_8))

    companion object {
        fun parse(resource: PublicResource, map: String?, parameters: Parameters): PublicQuery {
            if (map != null && WsPayloadValidator.validateMapName(map) != null) invalid("Invalid map name")
            val allowed = when (resource) {
                PublicResource.MAPS -> setOf("limit", "cursor")
                PublicResource.REPLAY -> setOf("category")
                else -> setOf("limit", "cursor", "category")
            }
            if (parameters.entries().any { it.key !in allowed || it.value.size != 1 }) {
                invalid("Unknown or repeated query parameter")
            }
            val category = parameters["category"] ?: if (map != null) "pro" else null
            if (category != null && category !in setOf("pro", "nub")) invalid("category must be pro or nub")
            val limit = parameters["limit"]?.let { it.toIntOrNull() ?: invalid("Invalid limit") } ?: 25
            if (limit !in 1..100) invalid("limit must be between 1 and 100")
            val query = PublicQuery(resource, map, category, limit, emptyList())
            val token = parameters["cursor"] ?: return query
            if (token.length !in 1..2048) invalid("Invalid cursor")
            val parts = try {
                Json.decodeFromString<List<String>>(Base64.getUrlDecoder().decode(token).toString(Charsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                invalid("Invalid cursor")
            }
            val keys = parts.drop(3)
            val valid = when (resource) {
                PublicResource.MAPS -> keys.size == 1 && WsPayloadValidator.validateMapName(keys[0]) == null
                PublicResource.WORLD_RECORDS -> keys.size == 2 && WsPayloadValidator.validateMapName(keys[0]) == null &&
                    keys[1] in setOf("pro", "nub") && (category == null || category == keys[1])
                PublicResource.LEADERBOARD -> keys.size == 2 && keys[0].toLongOrNull() != null &&
                    keys[1].length in 1..32
                PublicResource.REPLAY -> false
            }
            if (!valid || parts.take(3) != query.scope) invalid("Invalid cursor")
            return query.copy(after = keys)
        }

        private fun invalid(detail: String): Nothing = throw InvalidPublicQuery(detail)
    }
}

@Serializable
internal data class PublicPage<T>(val items: List<T>, @SerialName("next_cursor") val nextCursor: String?)

internal fun <T> PublicQuery.page(rows: List<T>, keys: (T) -> List<String>): PublicPage<T> {
    val items = rows.take(limit)
    val next = if (rows.size > limit) cursor(keys(items.last())) else null
    return PublicPage(items, next)
}
