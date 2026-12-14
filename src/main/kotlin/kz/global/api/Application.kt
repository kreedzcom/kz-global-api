package kz.global.api

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.metrics.micrometer.*
import io.ktor.server.netty.EngineMain
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kz.global.api.api.*
import kz.global.api.auth.configureAdminAuth
import kz.global.api.config.loadAppConfig
import kz.global.api.db.DatabaseFactory
import kz.global.api.di.appModule
import kz.global.api.di.handlersModule
import kz.global.api.domain.replays.KrpReplayValidator
import kz.global.api.domain.replays.ReplayService
import kz.global.api.jobs.EventLogRetentionJob
import kz.global.api.security.constantTimeEquals
import kz.global.api.ws.ConnectedServersRegistry
import kz.global.api.ws.gameServerWsRoute
import org.koin.core.qualifier.named
import org.koin.ktor.ext.*
import org.koin.ktor.plugin.Koin
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

fun main(args: Array<String>) {
    KrpReplayValidator.checkDecoder()
    LoggerFactory.getLogger("Application").info("Zstandard replay decoder check passed")
    if (args.singleOrNull() == "--check-replay-decoder") return

    EngineMain.main(args)
}

fun Application.module() = configureModule(5.seconds)

internal fun Application.configureModule(accessCheckInterval: kotlin.time.Duration) {

    val log = LoggerFactory.getLogger("Application")
    val config = loadAppConfig()

    val prometheusRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    install(MicrometerMetrics) {
        registry = prometheusRegistry
        distributionStatisticConfig = DistributionStatisticConfig.builder().percentilesHistogram(true).build()
    }

    install(Koin) {
        modules(appModule(config, prometheusRegistry), handlersModule())
    }

    val db by inject<DatabaseFactory>()
    db.connect()
    getKoin().get<EventLogRetentionJob>().start()

    install(WebSockets) {
        pingPeriod = 30.seconds
        timeout = 60.seconds
        maxFrameSize = config.security.maxWsFrameBytes
    }

    install(ContentNegotiation) {
        json()
    }

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            log.error("Unhandled exception: {}", cause.message, cause)
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Internal server error"))
        }
    }

    install(Authentication) {
        configureAdminAuth(config.admin)
    }

    val rateLimiters by inject<kz.global.api.security.WsRateLimiters>()
    launch {
        while (isActive) {
            delay(60.seconds)
            rateLimiters.evictExpired()
        }
    }
    val registry by inject<ConnectedServersRegistry>()
    val replays by inject<ReplayService>()
    launch {
        val service = replays
        while (isActive) {
            delay(30.seconds)
            service.evictStaleUploads()
        }
    }
    monitor.subscribe(ApplicationStopPreparing) {
        log.info("Shutdown initiated — draining new traffic...")
        registry.beginDrain()
        runBlocking {
            delay(6.seconds)
            log.info("Closing WebSocket sessions...")
            registry.closeAll()
        }
        runCatching { getKoin().get<CoroutineScope>(named("applicationCoroutineScope")).cancel() }
            .onFailure { e -> log.warn("Failed to cancel application scope: {}", e.message) }
        if (!config.database.url.startsWith("jdbc:h2:")) {
            runCatching { db.close() }
                .onFailure { e -> log.warn("Failed to close database pool: {}", e.message) }
        }
    }

    routing {
        get("/health") {
            call.respond(HttpStatusCode.OK)
        }
        get("/ready") {
            if (registry.isDraining() || !db.ping()) {
                call.respond(HttpStatusCode.ServiceUnavailable)
                return@get
            }
            call.respond(HttpStatusCode.OK)
        }
        get("/metrics") {
            val metricsKey = config.security.metricsBearerKey
            if (metricsKey != null) {
                val token = call.request.headers["Authorization"]
                    ?.removePrefix("Bearer ")
                    ?.trim()
                if (!constantTimeEquals(token, metricsKey)) {
                    call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Unauthorized"))
                    return@get
                }
            }
            call.respond(prometheusRegistry.scrape())
        }
        gameServerWsRoute(config.security.trustedGameServerProxies, accessCheckInterval)
        publicRoutes(maxConcurrent = minOf(4, (config.database.maximumPoolSize - 1).coerceAtLeast(1)))
        serversRoute()
        pluginVersionsRoute()
        recordsRoute()
        mapTimesRoute()
        playersRoute()
        mapsReplayRoute()
        eventLogRoute()
    }

}
