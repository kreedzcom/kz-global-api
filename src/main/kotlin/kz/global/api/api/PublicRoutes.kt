package kz.global.api.api

import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.*
import io.ktor.server.http.content.staticResources
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kz.global.api.domain.rankings.PublicRankings
import kz.global.api.storage.R2Client
import org.koin.ktor.ext.inject
import org.slf4j.LoggerFactory
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val problemType = ContentType.parse("application/problem+json")
private val publicLog = LoggerFactory.getLogger("PublicRestApi")

@Serializable
private data class Problem(val title: String, val status: Int, val detail: String)

private suspend fun ApplicationCall.problem(code: HttpStatusCode, detail: String) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(Json.encodeToString(Problem(code.description, code.value, detail)), problemType, code)
}

private suspend fun ApplicationCall.respondPublicJson(json: String) {
    if (request.httpMethod == HttpMethod.Head) {
        respond(object : OutgoingContent.NoContent() {
            override val status = HttpStatusCode.OK
            override val contentType = ContentType.Application.Json
            override val contentLength = json.toByteArray(Charsets.UTF_8).size.toLong()
        })
    } else {
        respondText(json, ContentType.Application.Json)
    }
}

private data class CachedResponse(val json: String, val next: String?, val etag: String, val created: TimeMark) {
    val age get() = created.elapsedNow().inWholeSeconds
}

private class PublicReads(val rankings: PublicRankings, maxConcurrent: Int, registry: MeterRegistry, val clock: TimeSource) {
    private val permits = Semaphore(maxConcurrent)
    private val cache = LinkedHashMap<PublicQuery, CachedResponse>(128, 0.75f, true)

    init {
        registry.gauge("kz.public.reads.active", permits) { (maxConcurrent - it.availablePermits).toDouble() }
    }

    suspend fun <T> admitted(call: ApplicationCall, block: suspend () -> T): T? {
        if (!permits.tryAcquire()) {
            call.response.header(HttpHeaders.RetryAfter, "1")
            call.problem(HttpStatusCode.ServiceUnavailable, "Public reads are busy. Retry shortly.")
            return null
        }
        return try { block() } finally { permits.release() }
    }

    suspend inline fun <reified T> collection(
        call: ApplicationCall, query: PublicQuery, crossinline load: suspend () -> PublicPage<T>?,
    ) = cached(call, query, nextCursor = { it.nextCursor }) { load() }

    suspend inline fun <reified T> cached(
        call: ApplicationCall,
        query: PublicQuery,
        maxAge: Long = 15,
        crossinline nextCursor: (T) -> String? = { null },
        crossinline load: suspend () -> T?,
    ) {
        val hit = synchronized(cache) { cache[query]?.takeIf { it.age < maxAge } }
        val result = hit ?: admitted(call) {
            val page = load()
            if (page == null) {
                call.problem(HttpStatusCode.NotFound, "Ranked resource not found")
                return@admitted null
            }
            val json = Json.encodeToString(page)
            val digest = MessageDigest.getInstance("SHA-256").digest(json.toByteArray())
            val etag = "\"" + HexFormat.of().formatHex(digest) + "\""
            CachedResponse(json, nextCursor(page), etag, clock.markNow()).also {
                synchronized(cache) {
                    cache[query] = it
                    if (cache.size > 256) cache.remove(cache.keys.first())
                }
            }
        } ?: return

        call.response.header(HttpHeaders.CacheControl, "public, max-age=${maxAge - result.age.coerceIn(0, maxAge)}")
        call.response.header(HttpHeaders.ETag, result.etag)
        result.next?.let { next ->
            val params = Parameters.build {
                query.category?.let { append("category", it) }
                if (query.resource.acceptsMapFilter) query.subject?.let { append("map", it) }
                if (query.replaysOnly) append("has_replay", "true")
                if (query.bestOnly) append("best_only", "true")
                query.sortParameter?.let { append("sort", it) }
                append("limit", query.limit.toString())
                if (query.playerPage != null) {
                    query.playerPage.search?.let { append("search", it) }
                    append("sort", query.playerPage.sort)
                    append("page", next)
                } else append("cursor", next)
            }
            call.response.header(HttpHeaders.Link, "<${call.request.path()}?${params.formUrlEncode()}>; rel=\"next\"")
        }
        val tags = call.request.headers.getAll(HttpHeaders.IfNoneMatch).orEmpty().flatMap { it.split(',') }
        if (tags.any { it.trim() == "*" || it.trim().removePrefix("W/") == result.etag }) {
            call.respond(HttpStatusCode.NotModified)
        } else {
            call.respondPublicJson(result.json)
        }
    }
}

fun Route.publicRoutes(maxConcurrent: Int = 4, clock: TimeSource = TimeSource.Monotonic) {
    val storage by inject<R2Client>()
    val registry by inject<MeterRegistry>()
    val reads = PublicReads(PublicRankings(), maxConcurrent, registry, clock)
    route("/v1") {
        staticResources("/docs", "public-docs")
        val spec = checkNotNull(PublicQuery::class.java.getResource("/openapi.json")).readText()
        get("/openapi.json") {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            call.respondText(spec, ContentType.Application.Json)
        }
        publicResource("/overview", PublicResource.OVERVIEW) { query ->
            reads.cached(this, query, maxAge = 300) { reads.rankings.overview() }
        }
        publicResource("/maps", PublicResource.MAPS) { query ->
            reads.collection(this, query) {
                val offset = (query.pageNumber - 1L) * query.limit
                val maps = reads.rankings.maps(query.after.firstOrNull(), query.limit + 1, offset)
                query.page(maps.items) { listOf(it.name) }.copy(totalCount = maps.totalCount)
            }
        }
        publicResource("/global-best-times", PublicResource.GLOBAL_BEST_TIMES) { query ->
            reads.collection(this, query) {
                val runs = reads.rankings.globalBestTimes(
                    query.subject, query.category, query.after, query.limit + 1, query.replaysOnly, query.sort,
                )
                query.page(runs, query.sort::cursorKeys)
            }
        }
        publicResource("/replays", PublicResource.REPLAYS) { query ->
            reads.collection(this, query) {
                val runs = reads.rankings.recentReplays(query.subject, query.category, query.after, query.limit + 1, query.bestOnly)
                query.page(runs) {
                    listOf(checkNotNull(it.submittedAt), it.id)
                }
            }
        }
        publicResource("/maps/{map}/leaderboard", PublicResource.LEADERBOARD) { query ->
            reads.collection(this, query) {
                reads.rankings.leaderboard(query.subject!!, query.category!!, query.after, query.limit + 1)?.let { rows ->
                    query.page(rows) { listOf(it.timeMs.toString(), it.steamid) }
                }
            }
        }
        publicResource("/maps/{map}/replay", PublicResource.REPLAY) { query ->
            reads.admitted(this) {
                redirectReplay(storage, reads.rankings.replayKey(query.subject!!, query.category!!))
            }
        }
        publicResource("/players", PublicResource.PLAYERS) { query ->
            if (query.playerPage != null) {
                reads.cached(this, query, nextCursor = { it.nextPage() }) {
                    reads.rankings.playerDirectory(query.playerPage)
                }
            } else reads.collection(this, query) {
                query.page(reads.rankings.players(query.after.firstOrNull(), query.limit + 1)) { listOf(it.steamid) }
            }
        }
        publicResource("/players/{steamid}/personal-bests", PublicResource.PERSONAL_BESTS) { query ->
            if (query.playerPage != null) {
                reads.cached(this, query, nextCursor = { it.nextPage() }) {
                    reads.rankings.personalBestPage(query.subject!!, query.category, query.playerPage)
                }
            } else reads.collection(this, query) {
                query.page(reads.rankings.personalBests(query.subject!!, query.category, query.after, query.limit + 1)) {
                    listOf(it.map, it.category)
                }
            }
        }
        publicResource("/records/{id}", PublicResource.RECORD) { query ->
            reads.admitted(this) {
                val run = reads.rankings.record(Uuid.parse(query.subject!!))
                if (run == null) {
                    problem(HttpStatusCode.NotFound, "Ranked record not found")
                } else {
                    response.header(HttpHeaders.CacheControl, "no-store")
                    respondPublicJson(Json.encodeToString(run))
                }
            }
        }
        publicResource("/records/{id}/replay", PublicResource.RECORD_REPLAY) { query ->
            reads.admitted(this) {
                redirectReplay(storage, reads.rankings.replayKey(Uuid.parse(query.subject!!)))
            }
        }
        route("/{unmatched...}") {
            handle {
                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                call.problem(HttpStatusCode.NotFound, "Unknown API resource")
            }
        }
    }
}

private suspend fun ApplicationCall.redirectReplay(storage: R2Client, key: String?) {
    if (key == null) {
        problem(HttpStatusCode.NotFound, "Replay not found")
        return
    }
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header(HttpHeaders.Location, storage.presignedGetUrl(key, 5.minutes))
    respond(HttpStatusCode.TemporaryRedirect)
}

private fun Route.publicResource(
    path: String, resource: PublicResource, serve: suspend ApplicationCall.(PublicQuery) -> Unit,
) = route(path) {
    val allow = if (resource.isReplay) "GET, OPTIONS" else "GET, HEAD, OPTIONS"
    handle {
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header(HttpHeaders.AccessControlExposeHeaders, "ETag, Link, Retry-After")
        when (call.request.httpMethod) {
            HttpMethod.Options -> {
                call.response.header(HttpHeaders.Allow, allow)
                call.response.header(HttpHeaders.AccessControlAllowMethods, allow)
                call.response.header(HttpHeaders.AccessControlAllowHeaders, "If-None-Match")
                call.respond(HttpStatusCode.NoContent)
            }
            HttpMethod.Get, HttpMethod.Head -> {
                if (resource.isReplay && call.request.httpMethod == HttpMethod.Head) {
                    call.response.header(HttpHeaders.Allow, allow)
                    call.problem(HttpStatusCode.MethodNotAllowed, "Replay downloads require GET")
                    return@handle
                }
                try {
                    val subject = call.pathParameters["map"] ?: call.pathParameters["steamid"] ?: call.pathParameters["id"]
                    call.serve(PublicQuery.parse(resource, subject, call.request.queryParameters))
                } catch (invalid: InvalidPublicQuery) {
                    call.problem(HttpStatusCode.BadRequest, invalid.message ?: "Invalid query")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    publicLog.error("Failed public read for {}", resource, failure)
                    if (call.response.isCommitted) throw failure
                    call.problem(HttpStatusCode.InternalServerError, "Unable to complete the request")
                }
            }
            else -> {
                call.response.header(HttpHeaders.Allow, allow)
                call.problem(HttpStatusCode.MethodNotAllowed, "Unsupported method for this resource")
            }
        }
    }
}
