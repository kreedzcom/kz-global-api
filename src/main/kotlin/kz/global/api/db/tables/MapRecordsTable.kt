package kz.global.api.db.tables

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.datetime.CurrentTimestamp
import org.jetbrains.exposed.v1.datetime.timestamp

object MapRecordsTable : Table("map_record") {

    val id = uuid("id")
    val serverId = integer("server_id").references(GameServersTable.id)
    val playerSteamid = varchar("player_steamid", 32).references(PlayersTable.steamid)
    val mapName = varchar("map_name", 255).references(MapsTable.name)
    val bspSha256 = varchar("bsp_sha256", 64).nullable()
    val approvalGeneration = varchar("approval_generation", 36).nullable()
    val timeMs = long("time_ms")
    val checkpoints = integer("checkpoints")
    val gochecks = integer("gochecks")
    val localUid = varchar("local_uid", 64)
    val replayR2Key = varchar("replay_r2_key", 255).nullable()
    val flagged = bool("flagged").default(false)
    val flagReason = varchar("flag_reason", 255).nullable()
    val reviewed = bool("reviewed").default(false)
    val leaderboardPending = bool("leaderboard_pending").default(false)
    val pluginVersionId = integer("plugin_version_id").references(PluginVersionsTable.id)
    val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)

    fun leaderboardEligible() = (flagged eq false) and (leaderboardPending eq false) and onActiveRevision()

    fun onActiveRevision() = exists(MapsTable.select(MapsTable.name).where {
        (MapsTable.name eq mapName) and (MapsTable.activeBspSha256 eq bspSha256)
    })

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex("uq_map_record_server_uid", serverId, localUid)
        index(false, playerSteamid, mapName)
        index(false, mapName)
        index(false, timeMs)
    }

}
