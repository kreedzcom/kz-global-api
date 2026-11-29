package kz.global.api.support

import kz.global.api.db.tables.MapRevisionsTable
import kz.global.api.db.tables.MapsTable
import kz.global.api.domain.maps.BspIdentity
import kz.global.api.ws.AddRecordPayload
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

val TEST_BSP = BspIdentity("1".repeat(64), 0)
const val TEST_GENERATION = "de3e8f30-db0f-451a-a055-5e88f1d0ce13"

fun approveTestMap(map: String) {
    MapsTable.insertIgnore { it[name] = map }
    MapRevisionsTable.insertIgnore {
        it[mapName] = map
        it[sha256] = TEST_BSP.sha256
        it[crc32] = TEST_BSP.crc32
    }
    MapsTable.update({ MapsTable.name eq map }) {
        it[activeBspSha256] = TEST_BSP.sha256
        it[approvalGeneration] = TEST_GENERATION
    }
}

fun setTestMapMinimumTime(map: String, time: Long) {
    approveTestMap(map)
    MapRevisionsTable.update({ MapRevisionsTable.mapName eq map }) {
        it[minTimeMs] = time
        it[minTimeUpdatedBy] = "admin"
        it[minTimeUpdatedAt] = kotlin.time.Clock.System.now()
    }
}

fun approvedRecordPayload(
    steamid: String, mapName: String, timeMs: Long, localUid: String, checkpoints: Int, gochecks: Int,
): AddRecordPayload {
    transaction { approveTestMap(mapName) }
    return AddRecordPayload(steamid, mapName, timeMs, localUid, checkpoints, gochecks, TEST_BSP, TEST_GENERATION)
}
