package kz.global.api.domain.replays

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kz.global.api.db.tables.MapRecordsTable
import kz.global.api.db.tables.ReplayAttempts as attempts
import kz.global.api.storage.R2Client
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

internal class ReplayCleanup(private val r2: R2Client, private val clock: Clock = Clock.System) {
    private val log = LoggerFactory.getLogger(ReplayCleanup::class.java)

    suspend fun sweep() = withContext(Dispatchers.IO) {
        while (true) {
            val keys = suspendTransaction {
                attempts.select(attempts.key).where { attempts.cleanupAt lessEq clock.now() }
                    .orderBy(attempts.cleanupAt).limit(64).map { it[attempts.key] }
            }
            if (keys.isEmpty()) break
            for (key in keys) clean(key)
        }
    }

    suspend fun clean(key: String) {
        val secondPass = suspendTransaction {
            val row = attempts.selectAll().where { attempts.key eq key }.forUpdate().singleOrNull()
                ?: return@suspendTransaction null
            if (row[attempts.cleanupAt] > clock.now()) return@suspendTransaction null
            val attached = MapRecordsTable.select(MapRecordsTable.id).where {
                (MapRecordsTable.id eq row[attempts.record]) and (MapRecordsTable.replayR2Key eq key)
            }.any()
            if (attached) {
                attempts.deleteWhere { attempts.key eq key }
                return@suspendTransaction null
            }
            attempts.update({ attempts.key eq key }) {
                it[claimed] = true
                it[cleanupAt] = clock.now() + 1.hours
            }
            row[attempts.deletedOnce]
        } ?: return
        try {
            if (withTimeoutOrNull(2.minutes) { r2.delete(key); true } != true) return
            suspendTransaction {
                if (secondPass) attempts.deleteWhere { attempts.key eq key }
                else attempts.update({ attempts.key eq key }) {
                    // Repeat deletion after the PUT timeout, including a late remote completion.
                    it[deletedOnce] = true
                    it[cleanupAt] = clock.now() + 24.hours
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Will retry abandoned replay cleanup for {}", key, e)
        }
    }
}
