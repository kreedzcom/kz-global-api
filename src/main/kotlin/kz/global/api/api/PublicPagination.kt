package kz.global.api.api

import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kz.global.api.domain.rankings.PlayerPageRequest
import kz.global.api.domain.rankings.GlobalBestTimeSort
import kz.global.api.security.WsPayloadValidator
import java.util.Base64
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal enum class PublicResource {
    MAPS, GLOBAL_BEST_TIMES, LEADERBOARD, REPLAY, REPLAYS, PLAYERS, PERSONAL_BESTS, RECORD, RECORD_REPLAY, OVERVIEW;

    val isReplay get() = this == REPLAY || this == RECORD_REPLAY
    val acceptsMapFilter get() = this == GLOBAL_BEST_TIMES || this == REPLAYS
}

internal class InvalidPublicQuery(message: String) : RuntimeException(message)

internal data class PublicQuery(
    val resource: PublicResource,
    val subject: String?,
    val category: String?,
    val limit: Int,
    val after: List<String>,
    val replaysOnly: Boolean = false,
    val bestOnly: Boolean = false,
    val sort: GlobalBestTimeSort = GlobalBestTimeSort.default,
    val pageNumber: Int = 1,
    val playerPage: PlayerPageRequest? = null,
) {
    val sortParameter get() = sort.parameter.takeUnless { sort == GlobalBestTimeSort.default }

    private val scope get() = buildList {
        add(resource.name)
        add(subject.orEmpty())
        add(category.orEmpty())
        if (replaysOnly) add("has_replay")
        if (bestOnly) add("best_only")
        sortParameter?.let { add("sort=$it") }
    }

    fun cursor(keys: List<String>): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(Json.encodeToString(scope + keys).toByteArray(Charsets.UTF_8))

    companion object {
        fun parse(resource: PublicResource, pathSubject: String?, parameters: Parameters): PublicQuery {
            val subject = if (resource.acceptsMapFilter) parameters["map"] else pathSubject
            when (resource) {
                PublicResource.LEADERBOARD, PublicResource.REPLAY, PublicResource.GLOBAL_BEST_TIMES, PublicResource.REPLAYS ->
                    if (subject != null && WsPayloadValidator.validateMapName(subject) != null) invalid("Invalid map name")
                PublicResource.PERSONAL_BESTS ->
                    if (subject == null || WsPayloadValidator.validateSteamId(subject) != null) invalid("Invalid SteamID")
                PublicResource.RECORD, PublicResource.RECORD_REPLAY ->
                    if (subject == null || runCatching { Uuid.parse(subject) }.isFailure) invalid("Invalid record ID")
                else -> Unit
            }
            val allowed = when (resource) {
                PublicResource.MAPS -> setOf("limit", "cursor", "page")
                PublicResource.PLAYERS -> setOf("limit", "cursor", "page", "search", "sort")
                PublicResource.PERSONAL_BESTS -> setOf("limit", "cursor", "page", "search", "sort", "category")
                PublicResource.GLOBAL_BEST_TIMES -> setOf("limit", "cursor", "category", "map", "has_replay", "sort")
                PublicResource.REPLAYS -> setOf("limit", "cursor", "category", "map", "best_only")
                PublicResource.RECORD, PublicResource.RECORD_REPLAY, PublicResource.OVERVIEW -> emptySet()
                PublicResource.REPLAY -> setOf("category")
                else -> setOf("limit", "cursor", "category")
            }
            if (parameters.entries().any { it.key !in allowed || it.value.size != 1 }) {
                invalid("Unknown or repeated query parameter")
            }
            val category = parameters["category"] ?: if (resource == PublicResource.LEADERBOARD || resource == PublicResource.REPLAY) "pro" else null
            if (category != null && category !in setOf("pro", "nub")) invalid("category must be pro or nub")
            val limit = parameters["limit"]?.let { it.toIntOrNull() ?: invalid("Invalid limit") } ?: 25
            if (limit !in 1..100) invalid("limit must be between 1 and 100")
            val replaysOnly = parameters["has_replay"]?.let {
                it.toBooleanStrictOrNull() ?: invalid("has_replay must be true or false")
            } ?: false
            val bestOnly = parameters["best_only"]?.let {
                it.toBooleanStrictOrNull() ?: invalid("best_only must be true or false")
            } ?: false
            val pageNumber = parameters["page"]?.let {
                if (parameters["cursor"] != null) invalid("Use either page or cursor")
                it.toIntOrNull()?.takeIf { page -> page > 0 } ?: invalid("page must be a positive integer")
            } ?: 1
            val playerResource = resource == PublicResource.PLAYERS || resource == PublicResource.PERSONAL_BESTS
            val sort = if (playerResource) GlobalBestTimeSort.default
                else GlobalBestTimeSort.parse(parameters["sort"] ?: "map") ?: invalid("Invalid sort")
            val playerPage = if (playerResource) parsePlayerPage(resource, parameters, pageNumber, limit) else null
            val query = PublicQuery(resource, subject, category, limit, emptyList(), replaysOnly, bestOnly, sort, pageNumber, playerPage)
            val token = parameters["cursor"] ?: return query
            if (token.length !in 1..2048) invalid("Invalid cursor")
            val parts = try {
                Json.decodeFromString<List<String>>(Base64.getUrlDecoder().decode(token).toString(Charsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                invalid("Invalid cursor")
            }
            val keys = parts.drop(query.scope.size)
            val valid = when (resource) {
                PublicResource.MAPS -> keys.size == 1 && WsPayloadValidator.validateMapName(keys[0]) == null
                PublicResource.PLAYERS -> keys.size == 1 && keys[0].length in 1..32
                PublicResource.GLOBAL_BEST_TIMES -> sort.validCursor(keys, category)
                PublicResource.PERSONAL_BESTS -> keys.size == 2 && WsPayloadValidator.validateMapName(keys[0]) == null &&
                    keys[1] in setOf("pro", "nub") && (category == null || category == keys[1])
                PublicResource.LEADERBOARD -> keys.size == 2 && keys[0].toLongOrNull() != null &&
                    keys[1].length in 1..32
                PublicResource.REPLAYS -> keys.size == 2 && keys[0].getOrNull(4) == '-' &&
                    runCatching { Instant.parse(keys[0]); Uuid.parse(keys[1]) }.isSuccess
                PublicResource.REPLAY, PublicResource.RECORD, PublicResource.RECORD_REPLAY, PublicResource.OVERVIEW -> false
            }
            if (!valid || parts.take(query.scope.size) != query.scope) invalid("Invalid cursor")
            return query.copy(after = keys)
        }

        private fun parsePlayerPage(
            resource: PublicResource, parameters: Parameters, number: Int, limit: Int,
        ): PlayerPageRequest? {
            if (parameters["page"] == null) {
                if (parameters["search"] != null || parameters["sort"] != null) invalid("search and sort require page")
                return null
            }
            val directory = resource == PublicResource.PLAYERS
            val sorts = if (directory) setOf("nickname", "last_seen", "personal_bests", "maps", "global_best_times")
                else setOf("map", "time", "submitted_at")
            val sort = parameters["sort"] ?: if (directory) "-last_seen" else "map"
            if (sort.removePrefix("-") !in sorts) invalid("Invalid player sort")
            val search = parameters["search"]?.trim()?.takeIf { it.isNotEmpty() }
            val maxLength = if (directory) 64 else 255
            if (search != null && (search.length > maxLength || search.any { it.isISOControl() })) invalid("Invalid search")
            return PlayerPageRequest(number, limit, search, sort)
        }

        private fun invalid(detail: String): Nothing = throw InvalidPublicQuery(detail)
    }
}

@Serializable
internal data class PublicPage<T>(
    val items: List<T>,
    @SerialName("next_cursor") val nextCursor: String?,
    @SerialName("total_count") val totalCount: Long? = null,
)

internal fun <T> PublicQuery.page(rows: List<T>, keys: (T) -> List<String>): PublicPage<T> {
    val items = rows.take(limit)
    val next = if (rows.size > limit) cursor(keys(items.last())) else null
    return PublicPage(items, next)
}
