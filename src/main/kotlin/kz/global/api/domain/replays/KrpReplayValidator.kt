package kz.global.api.domain.replays

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdException
import java.nio.charset.StandardCharsets

data class ReplayIdentity(
    val steamId: String,
    val mapName: String,
    val checkpoints: Int,
    val gochecks: Int,
)

sealed class KrpValidation {
    data class Accepted(val communityName: String?) : KrpValidation()

    data class Rejected(val reason: String) : KrpValidation()
}

object KrpRejectReason {
    const val DECODE = "Replay could not be decoded"
    const val TOO_LARGE = "Replay exceeds size limit"
    const val MAGIC = "Replay magic is invalid"
    const val VERSION = "Replay version is not supported"
    const val TRUNCATED = "Replay is truncated"
    const val SECTIONS = "Replay sections are corrupt"
    const val STEAM_ID = "Replay SteamID does not match"
    const val MAP = "Replay map does not match"
    const val CHECKPOINTS = "Replay checkpoints do not match"
    const val GOCHECKS = "Replay gochecks do not match"
}

/**
 * Structural check of a compressed KRP v1 or v2 replay. Confirms the file layout and that the
 * header identifies the same player, map, and checkpoint counts as the submitted run.
 * Frame bytes are not reconstructed.
 */
object KrpReplayValidator {

    private const val HEADER_SIZE = 256
    private const val COMMUNITY_OFFSET = 189
    private const val COMMUNITY_LENGTH = 24
    private const val MASK_BLOCKS = 2
    private const val FRAME_EVENT = 0
    private const val FRAME_DELTA = 1
    private const val FRAME_KEYFRAME = 2
    private const val MAX_DECOMPRESSED_BYTES = 100L * 1024 * 1024

    private const val MAGIC = 0x4B52502146494C45L

    private const val STEAM_ID_OFFSET = 48
    private const val STEAM_ID_LENGTH = 35
    private const val MAP_NAME_OFFSET = 83
    private const val MAP_NAME_LENGTH = 64
    private const val CHECKPOINTS_OFFSET = 151
    private const val TELEPORTS_OFFSET = 155
    private const val SIZE_TYPES_OFFSET = 173
    private const val SIZE_FLAGS_OFFSET = 177
    private const val SIZE_DATA_OFFSET = 181
    private const val SIZE_EVENTS_OFFSET = 185

    fun checkDecoder() = withDecoder {
        val expected = "KRP decoder check".encodeToByteArray()
        val compressed = Zstd.compress(expected)
        val size = Zstd.getFrameContentSize(compressed)
        val decoded = Zstd.decompress(compressed, expected.size)
        check(size == expected.size.toLong() && decoded.contentEquals(expected)) {
            "Zstandard replay decoder failed its startup check"
        }
    }

    fun validate(compressed: ByteArray, identity: ReplayIdentity): KrpValidation = withDecoder {
        val body = try {
            val size = Zstd.getFrameContentSize(compressed)
            if (size <= 0L) {
                return@withDecoder KrpValidation.Rejected(KrpRejectReason.DECODE)
            }
            if (size > MAX_DECOMPRESSED_BYTES) {
                return@withDecoder KrpValidation.Rejected(KrpRejectReason.TOO_LARGE)
            }

            val decoded = Zstd.decompress(compressed, size.toInt())
            if (decoded.size.toLong() != size) {
                return@withDecoder KrpValidation.Rejected(KrpRejectReason.DECODE)
            }
            decoded
        } catch (_: ZstdException) {
            return@withDecoder KrpValidation.Rejected(KrpRejectReason.DECODE)
        }

        val structural = validateStructure(body)
        if (structural != null) {
            return@withDecoder KrpValidation.Rejected(structural)
        }
        matchHeader(body, identity)
    }

    private inline fun <T> withDecoder(operation: () -> T): T {
        try {
            return operation()
        } catch (error: LinkageError) {
            throw IllegalStateException("Zstandard replay decoder is unavailable", error)
        }
    }

    private fun validateStructure(body: ByteArray): String? {
        if (body.size < HEADER_SIZE) {
            return KrpRejectReason.TRUNCATED
        }
        val magic = readLongLE(body, 0)
        if (magic != MAGIC) {
            return KrpRejectReason.MAGIC
        }
        val frameSize = when (readLongLE(body, 8)) {
            1L -> 112
            2L -> 124
            else -> return KrpRejectReason.VERSION
        }

        val sizeTypes = readUIntLE(body, SIZE_TYPES_OFFSET)
        val sizeFlags = readUIntLE(body, SIZE_FLAGS_OFFSET)
        val sizeData = readUIntLE(body, SIZE_DATA_OFFSET)
        val sizeEvents = readUIntLE(body, SIZE_EVENTS_OFFSET)
        val total = HEADER_SIZE.toLong() + sizeTypes + sizeFlags + sizeData + sizeEvents
        if (total > body.size.toLong()) {
            return KrpRejectReason.TRUNCATED
        }
        if (sizeFlags % (MASK_BLOCKS * 8L) != 0L) {
            return KrpRejectReason.SECTIONS
        }

        val frameCount = sizeFlags / (MASK_BLOCKS * 8L)
        if (sizeTypes == 0L || body[HEADER_SIZE].toInt() != FRAME_KEYFRAME) {
            return KrpRejectReason.SECTIONS
        }
        return checkSections(body, sizeTypes, sizeFlags, sizeData, sizeEvents, frameCount, frameSize)
    }

    private fun checkSections(
        body: ByteArray,
        sizeTypes: Long,
        sizeFlags: Long,
        sizeData: Long,
        sizeEvents: Long,
        frameCount: Long,
        frameSize: Int,
    ): String? {
        val typesAt = HEADER_SIZE
        val flagsAt = typesAt + sizeTypes.toInt()
        val blockStream = (sizeFlags / MASK_BLOCKS).toInt()
        var rows = 0L
        var events = 0L
        var dataBytes = 0L

        for (index in 0L until sizeTypes) {
            when (body[typesAt + index.toInt()].toInt() and 0xFF) {
                FRAME_EVENT -> events++
                FRAME_DELTA, FRAME_KEYFRAME -> {
                    if (rows >= frameCount) {
                        return KrpRejectReason.SECTIONS
                    }
                    dataBytes += bitsInFrame(body, flagsAt, blockStream, rows, frameSize)
                    rows++
                }
                else -> return KrpRejectReason.SECTIONS
            }
        }
        if (rows != frameCount || events != sizeEvents || dataBytes != sizeData) {
            return KrpRejectReason.SECTIONS
        }
        return null
    }

    private fun bitsInFrame(body: ByteArray, flagsAt: Int, blockStream: Int, row: Long, frameSize: Int): Int {
        var count = 0
        for (block in 0 until MASK_BLOCKS) {
            val value = readLongLE(body, flagsAt + block * blockStream + (row * 8).toInt())
            val mask = if (block == 0) -1L else (1L shl (frameSize - 64)) - 1
            count += (value and mask).countOneBits()
        }
        return count
    }

    private fun matchHeader(body: ByteArray, identity: ReplayIdentity): KrpValidation {
        val steamId = cString(body, STEAM_ID_OFFSET, STEAM_ID_LENGTH)
        if (steamId != identity.steamId) {
            return KrpValidation.Rejected(KrpRejectReason.STEAM_ID)
        }
        val mapName = cString(body, MAP_NAME_OFFSET, MAP_NAME_LENGTH)
        if (mapName != identity.mapName) {
            return KrpValidation.Rejected(KrpRejectReason.MAP)
        }
        val checkpoints = readUIntLE(body, CHECKPOINTS_OFFSET)
        if (checkpoints != identity.checkpoints.toLong()) {
            return KrpValidation.Rejected(KrpRejectReason.CHECKPOINTS)
        }
        val gochecks = readUIntLE(body, TELEPORTS_OFFSET)
        if (gochecks != identity.gochecks.toLong()) {
            return KrpValidation.Rejected(KrpRejectReason.GOCHECKS)
        }
        return KrpValidation.Accepted(if (readLongLE(body, 8) == 2L) communityName(body) else null)
    }

    private fun communityName(body: ByteArray): String? {
        val end = (COMMUNITY_OFFSET until COMMUNITY_OFFSET + COMMUNITY_LENGTH).firstOrNull { body[it] == 0.toByte() }
            ?: return null
        val name = try {
            body.decodeToString(COMMUNITY_OFFSET, end, throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            return null
        }
        if (name.any(Char::isISOControl)) return null
        return name.trim().ifEmpty { null }
    }

    private fun cString(body: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && body[end] != 0.toByte()) {
            end++
        }
        return String(body, offset, end - offset, StandardCharsets.UTF_8)
    }

    private fun readUIntLE(body: ByteArray, offset: Int): Long {
        return (body[offset].toLong() and 0xFF) or
            ((body[offset + 1].toLong() and 0xFF) shl 8) or
            ((body[offset + 2].toLong() and 0xFF) shl 16) or
            ((body[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun readLongLE(body: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = value or ((body[offset + index].toLong() and 0xFF) shl (8 * index))
        }
        return value
    }
}
