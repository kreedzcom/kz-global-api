package kz.global.api.db.tables

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

object MapRevisionsTable : Table("map_revision") {
    val mapName = varchar("map_name", 255).references(MapsTable.name)
    val sha256 = varchar("bsp_sha256", 64)
    val crc32 = long("bsp_crc32")
    val minTimeUpdatedBy = varchar("min_time_updated_by", 64).nullable()
    val minTimeUpdatedAt = timestamp("min_time_updated_at").nullable()
    val minTimeMs = long("min_time_ms").nullable()

    override val primaryKey = PrimaryKey(mapName, sha256)
}

object LegacyReplayCleanupTable : Table("legacy_replay_cleanup") {
    val objectKey = varchar("object_key", 255)
    override val primaryKey = PrimaryKey(objectKey)
}
