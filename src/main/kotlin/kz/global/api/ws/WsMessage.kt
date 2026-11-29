package kz.global.api.ws

import kz.global.api.domain.maps.BspIdentity
import kz.global.api.domain.maps.MapApproval
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// ─── Message type constants ─────────────────────────────────────────────────

object MsgType {
    // Inbound (plugin → API)
    const val HELLO = 1
    const val MAP_CHANGE = 2
    const val PLAYER_JOIN = 3
    const val PLAYER_LEAVE = 4
    const val WANT_MAP_INFO = 5
    const val WANT_COURSE_TOP = 6
    const val WANT_PLAYER_RECORDS = 7
    const val ADD_RECORD = 8
    const val GET_REPLAY = 9
    const val CHECK_MAP_APPROVAL = 10

    // Outbound (API → plugin)
    const val HELLO_ACK = 101
    const val MAP_INFO = 102
    const val COURSE_TOP = 103
    const val PLAYER_RECORDS = 104
    const val RECORD_ACK = 105
    const val FILE_ACK = 106
    const val WR_BROADCAST = 107
    const val GET_REPLAY_ACK = 108
    const val DEL_RECORD_NOTIFY = 109
    const val MAP_APPROVAL = 110
    const val ERROR = 199
}

// ─── Envelope ────────────────────────────────────────────────────────────────

@Serializable
data class WsEnvelope(
    @SerialName("msg_type") val msgType: Int,
    @SerialName("msg_id") val msgId: Long = 0,
    val data: JsonElement = JsonObject(emptyMap()),
)

// ─── Inbound payloads ────────────────────────────────────────────────────────

@Serializable
data class HelloPayload(
    @SerialName("plugin_version") val pluginVersion: String,
    @SerialName("plugin_checksum") val pluginChecksum: String,
    @SerialName("map_name") val mapName: String,
    val bsp: BspIdentity? = null,
    @SerialName("map_load") val mapLoad: String? = null,
)

@Serializable
data class MapChangePayload(
    @SerialName("map_name") val mapName: String,
    val bsp: BspIdentity? = null,
    @SerialName("map_load") val mapLoad: String? = null,
)

@Serializable
data class PlayerJoinPayload(
    val steamid: String,
    val nickname: String,
)

@Serializable
data class PlayerLeavePayload(
    val steamid: String,
)

@Serializable
data class WantMapInfoPayload(
    @SerialName("map_name") val mapName: String,
)

@Serializable
data class WantCourseTopPayload(
    @SerialName("map_name") val mapName: String,
    val category: String = "nub",
    val limit: Int = 10,
    val offset: Int = 0,
)

@Serializable
data class WantPlayerRecordsPayload(
    val steamid: String,
    @SerialName("map_name") val mapName: String,
    val limit: Int = 50,
)

@Serializable
data class GetReplayPayload(
    @SerialName("map_name") val mapName: String,
)

@Serializable
data class AddRecordPayload(
    val steamid: String,
    @SerialName("map_name") val mapName: String,
    @SerialName("time_ms") val timeMs: Long,
    @SerialName("local_uid") val localUid: String,
    /** Checkpoint count (aggregate touches; not split times). Required; if [gochecks] is positive, this must be positive too. */
    val checkpoints: Int,
    /** Go-check count; `0` = pro run only; `> 0` = nub run only. */
    val gochecks: Int,
    val bsp: BspIdentity? = null,
    @SerialName("approval_generation") val approvalGeneration: String? = null,
)

// ─── Outbound payloads ───────────────────────────────────────────────────────

@Serializable
data class HelloAckPayload(
    @SerialName("heartbeat_interval") val heartbeatInterval: Int = 30,
    @SerialName("map_info") val mapInfo: MapInfoPayload? = null,
    val approval: MapApproval? = null,
)

@Serializable
data class MapInfoPayload(
    @SerialName("map_name") val mapName: String,
    @SerialName("wr_nub_steamid") val wrNubSteamid: String? = null,
    @SerialName("wr_nub_time_ms") val wrNubTimeMs: Long? = null,
    @SerialName("wr_pro_steamid") val wrProSteamid: String? = null,
    @SerialName("wr_pro_time_ms") val wrProTimeMs: Long? = null,
    @SerialName("preferred_replay_uid") val preferredReplayUid: String? = null,
    val type: Int? = null,
    val length: Int? = null,
    val difficulty: Int? = null,
    val bsp: BspIdentity? = null,
    @SerialName("map_load") val mapLoad: String? = null,
)

@Serializable
data class RecordAckPayload(
    val id: String,
    @SerialName("local_uid") val localUid: String,
    @SerialName("is_pb") val isPb: Boolean,
)

@Serializable
data class FileAckPayload(
    @SerialName("local_uid") val localUid: String,
    val status: Boolean,
    val playable: Boolean? = null,
    val code: String? = null,
)

@Serializable
data class PlayerJoinAckPayload(
    val steamid: String,
    @SerialName("is_banned") val isBanned: Boolean,
)

@Serializable
data class CourseTopEntry(
    val rank: Int,
    val steamid: String,
    val nickname: String,
    @SerialName("time_ms") val timeMs: Long,
    val checkpoints: Int,
    val gochecks: Int,
)

@Serializable
data class CourseTopPayload(
    @SerialName("map_name") val mapName: String,
    val category: String,
    val entries: List<CourseTopEntry>,
)

@Serializable
data class PlayerRecordEntry(
    @SerialName("map_name") val mapName: String,
    @SerialName("time_ms") val timeMs: Long,
    @SerialName("record_id") val recordId: String,
    val checkpoints: Int,
    val gochecks: Int,
)

@Serializable
data class PlayerRecordsPayload(
    val steamid: String,
    val records: List<PlayerRecordEntry>,
)

@Serializable
data class ErrorPayload(val message: String, val retryable: Boolean? = null, val code: String? = null)

@Serializable
data class GetReplayAckPayload(
    @SerialName("record_id") val recordId: String,
    val url: String,
    @SerialName("local_uid") val localUid: String,
    @SerialName("map_name") val mapName: String,
)

@Serializable
data class DelRecordNotifyPayload(
    @SerialName("record_id") val recordId: String,
    @SerialName("map_name") val mapName: String,
    @SerialName("local_uid") val localUid: String,
)
