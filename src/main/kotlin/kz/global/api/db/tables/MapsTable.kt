package kz.global.api.db.tables

import org.jetbrains.exposed.v1.core.Table

object MapsTable : Table("map") {

    val name = varchar("name", 255)
    val activeBspSha256 = varchar("active_bsp_sha256", 64).nullable()
    val approvalGeneration = varchar("approval_generation", 36).nullable()
    val checksum = varchar("checksum", 64).nullable()
    val type = varchar("type", 32).nullable()
    val length = float("length").nullable()
    val lengthTier = integer("length_tier").nullable()
    val difficulty = integer("difficulty").nullable()

    override val primaryKey = PrimaryKey(name)

}
