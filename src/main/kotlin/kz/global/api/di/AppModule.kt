package kz.global.api.di

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kz.global.api.config.AppConfig
import kz.global.api.db.DatabaseFactory
import kz.global.api.domain.broadcast.BroadcastService
import kz.global.api.domain.events.EventLogAdminService
import kz.global.api.domain.players.PlayerAdminService
import kz.global.api.domain.players.PlayerBanService
import kz.global.api.domain.records.LeaderboardRepairService
import kz.global.api.domain.records.RecordAdminService
import kz.global.api.domain.records.RecordService
import kz.global.api.domain.replays.ReplayService
import kz.global.api.domain.servers.ServerBrowserService
import kz.global.api.events.AuditLogger
import kz.global.api.events.KzEventBus
import kz.global.api.jobs.EventLogRetentionJob
import kz.global.api.metrics.KzMetrics
import kz.global.api.security.WsRateLimiters
import kz.global.api.storage.R2Client
import kz.global.api.ws.ConnectedServersRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.qualifier.named
import org.koin.dsl.module

fun appModule(config: AppConfig, prometheusRegistry: PrometheusMeterRegistry) = module {
    single { config }
    single { config.security }
    single { prometheusRegistry }
    single<MeterRegistry> { get<PrometheusMeterRegistry>() }
    single { DatabaseFactory(config.database, get()) }
    single { R2Client(config.r2) }
    single { KzEventBus() }
    single { AuditLogger() }
    single { ConnectedServersRegistry() }
    single { ServerBrowserService(get()) }
    single { WsRateLimiters(config.security) }
    single { PlayerBanService(get()) }
    single { PlayerAdminService() }
    single { EventLogAdminService() }
    single(named("applicationCoroutineScope")) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    single { KzMetrics(get(), get()) }
    single { LeaderboardRepairService() }
    single { RecordService(get(), get(), get(), get(), get()) }
    single {
        RecordAdminService(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(named("applicationCoroutineScope")),
        )
    }
    single { ReplayService(get(), get(), get()) }
    single { BroadcastService(get(), get(), Dispatchers.IO, get(named("applicationCoroutineScope"))) }
    single {
        EventLogRetentionJob(get(named("applicationCoroutineScope")), config.security)
    }
}
