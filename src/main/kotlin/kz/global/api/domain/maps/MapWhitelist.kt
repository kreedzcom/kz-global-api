package kz.global.api.domain.maps

import kz.global.api.db.tables.*
import kz.global.api.domain.records.LeaderboardRepairService
import kz.global.api.security.AdminActor
import kz.global.api.security.WsPayloadValidator
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import kotlin.uuid.Uuid
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class BspIdentity(
    val sha256: String,
    val crc32: Long,
) {
    fun valid(): Boolean = SHA256.matches(sha256) && crc32 in 0..0xffffffffL

    companion object {
        private val SHA256 = Regex("[0-9a-f]{64}")
    }
}

@Serializable
data class MapApproval(
    @SerialName("map_name") val mapName: String,
    val bsp: BspIdentity? = null,
    val generation: String? = null,
    @SerialName("map_load") val mapLoad: String? = null,
)

@Serializable
data class MapRevisionEntry(
    @SerialName("map_name") val mapName: String,
    val bsp: BspIdentity,
    val active: Boolean,
)

object MapWhitelist {
    private val version = AtomicLong()
    fun catalogVersion(): Long = version.get()

    fun validName(name: String): Boolean =
        name.length <= 63 && name != "." && name != ".." && WsPayloadValidator.validateMapName(name) == null

    fun lockMap(name: String): Boolean = MapsTable.select(MapsTable.name)
        .where { MapsTable.name eq name }.forUpdate().singleOrNull() != null

    fun active(name: String): ResultRow? = MapsTable.selectAll().where { MapsTable.name eq name }.singleOrNull()

    fun revision(name: String, sha: String): ResultRow? = MapRevisionsTable.selectAll().where {
        (MapRevisionsTable.mapName eq name) and (MapRevisionsTable.sha256 eq sha)
    }.singleOrNull()

    fun generation(name: String, bsp: BspIdentity?): String? {
        if (bsp == null || !bsp.valid()) return null
        val map = active(name) ?: return null
        if (map[MapsTable.activeBspSha256] != bsp.sha256) return null
        if (revision(name, bsp.sha256)?.get(MapRevisionsTable.crc32) != bsp.crc32) return null
        return map[MapsTable.approvalGeneration]
    }

    fun acceptsReplay(record: ResultRow): Boolean {
        val map = active(record[MapRecordsTable.mapName]) ?: return false
        val generation = record[MapRecordsTable.approvalGeneration] ?: return false
        return generation == map[MapsTable.approvalGeneration] &&
            record[MapRecordsTable.bspSha256] == map[MapsTable.activeBspSha256]
    }

    suspend fun decision(name: String, bsp: BspIdentity?, mapLoad: String? = null): MapApproval =
        suspendTransaction { MapApproval(name, bsp, generation(name, bsp), mapLoad) }

    suspend fun list(): List<MapRevisionEntry> = suspendTransaction {
        (MapRevisionsTable innerJoin MapsTable).selectAll()
            .orderBy(MapRevisionsTable.mapName to SortOrder.ASC, MapRevisionsTable.sha256 to SortOrder.ASC)
            .map {
                val sha = it[MapRevisionsTable.sha256]
                MapRevisionEntry(it[MapRevisionsTable.mapName], BspIdentity(sha, it[MapRevisionsTable.crc32]),
                    it[MapsTable.activeBspSha256] == sha)
            }
    }

    enum class Change { UPDATED, UNCHANGED, CHECKSUM_CONFLICT }

    suspend fun change(mapName: String, bsp: BspIdentity?, actor: String?): Change = suspendTransaction {
        if (bsp != null) MapsTable.insertIgnore { it[name] = mapName }
        if (!lockMap(mapName)) return@suspendTransaction Change.UNCHANGED
        val previous = active(mapName)?.get(MapsTable.activeBspSha256)
        if (bsp != null) {
            val existing = revision(mapName, bsp.sha256)
            if (existing == null) {
                MapRevisionsTable.insert {
                    it[MapRevisionsTable.mapName] = mapName
                    it[sha256] = bsp.sha256
                    it[crc32] = bsp.crc32
                }
            } else if (existing[MapRevisionsTable.crc32] != bsp.crc32) {
                return@suspendTransaction Change.CHECKSUM_CONFLICT
            }
        }
        if (previous == bsp?.sha256) return@suspendTransaction Change.UNCHANGED

        MapsTable.update({ MapsTable.name eq mapName }) {
            it[activeBspSha256] = bsp?.sha256
            it[approvalGeneration] = bsp?.let { Uuid.random().toString() }
        }
        LeaderboardRepairService().rebuildMap(mapName)
        val audit = buildJsonObject {
            put("map_name", mapName)
            put("previous_sha256", previous)
            put("new_sha256", bsp?.sha256)
            put("previous_crc32", previous?.let { revision(mapName, it)?.get(MapRevisionsTable.crc32) })
            put("new_crc32", bsp?.crc32)
        }
        EventLogTable.insert {
            it[eventType] = "MAP_WHITELIST_CHANGED"
            it[payload] = AdminActor.withActor(audit, actor).toString()
        }
        Change.UPDATED
    }.also { if (it == Change.UPDATED) version.incrementAndGet() }
}
