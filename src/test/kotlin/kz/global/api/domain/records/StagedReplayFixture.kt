package kz.global.api.domain.records

import kz.global.api.db.tables.ReplayAttempts
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal suspend fun RecordService.finalizeTestReplay(recordId: Uuid, key: String): Boolean {
    transaction { ReplayAttempts.begin(recordId, key, Clock.System.now()) }
    return finalizePendingLeaderboard(recordId, key)
}
