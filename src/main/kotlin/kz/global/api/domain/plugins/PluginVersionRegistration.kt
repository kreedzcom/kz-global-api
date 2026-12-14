package kz.global.api.domain.plugins

import java.sql.Connection
import kz.global.api.db.tables.PluginVersionsTable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction

// HELLO matches either platform. PostgreSQL must serialize even two first
// registrations where no matching row exists yet to lock.
internal suspend fun registerPluginVersion(
    version: String,
    linux: ByteArray,
    windows: ByteArray,
    cutoff: Boolean,
): Int? = suspendTransaction(transactionIsolation = Connection.TRANSACTION_SERIALIZABLE) {
    maxAttempts = 3
    val hashes = listOf(linux, windows)
    val existing = PluginVersionsTable.select(PluginVersionsTable.id).where {
        (PluginVersionsTable.semver eq version) and (
            (PluginVersionsTable.checksumLinux inList hashes) or
                (PluginVersionsTable.checksumWindows inList hashes)
        )
    }
    if (!existing.empty()) return@suspendTransaction null

    PluginVersionsTable.insert {
        it[semver] = version
        it[checksumLinux] = linux
        it[checksumWindows] = windows
        it[isCutoff] = cutoff
    }[PluginVersionsTable.id]
}
