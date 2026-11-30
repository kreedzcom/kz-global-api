package kz.global.api.db.tables

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.datetime.timestamp
import org.jetbrains.exposed.v1.jdbc.*
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal object ReplayAttempts : Table("replay_upload_attempt") {
    val key = varchar("object_key", 255)
    val record = uuid("record_id")
    val created = timestamp("created_at")
    val cleanupAt = timestamp("cleanup_at")
    val claimed = bool("claimed").default(false)
    val deletedOnce = bool("deleted_once").default(false)
    override val primaryKey = PrimaryKey(key)

    fun begin(id: Uuid, objectKey: String, now: Instant) {
        insert {
            it[key] = objectKey
            it[record] = id
            it[created] = now
            it[cleanupAt] = now + 24.hours
        }
    }

    // This conditional delete and the attachment must commit in the same transaction.
    fun consume(id: Uuid, objectKey: String) =
        deleteWhere { (record eq id) and (key eq objectKey) and (claimed eq false) } == 1
}
