package kz.global.api.domain.replays

import com.github.luben.zstd.Zstd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class KrpReplayValidatorTest {

    private val identity = ReplayIdentity(
        steamId = "STEAM_0:0:42",
        mapName = "kz_canyon",
        checkpoints = 3,
        gochecks = 1,
    )

    @Test
    fun `accepts a header that matches the submitted run`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_canyon", 3, 1)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertIs<KrpValidation.Accepted>(result)
    }

    @Test
    fun `rejects a steam id that does not match`() {
        val compressed = KrpFixtures.compress("STEAM_0:1:99", "kz_canyon", 3, 1, version = 2L)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.STEAM_ID)
    }

    @Test
    fun `rejects a map that does not match`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_other", 3, 1)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.MAP)
    }

    @Test
    fun `rejects checkpoints that do not match`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_canyon", 9, 1)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.CHECKPOINTS)
    }

    @Test
    fun `rejects gochecks that do not match`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_canyon", 3, 4)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.GOCHECKS)
    }

    @Test
    fun `rejects a bad magic`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_canyon", 3, 1, magic = 1L)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.MAGIC)
    }

    @Test
    fun `rejects an unsupported version`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_canyon", 3, 1, version = 3L)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.VERSION)
    }

    @Test
    fun `rejects corrupt sections`() {
        val compressed = KrpFixtures.compress("STEAM_0:0:42", "kz_canyon", 3, 1, sizeData = 0)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.SECTIONS)
    }

    @Test
    fun `rejects a body that is not a replay`() {
        val compressed = Zstd.compress(ByteArray(8))

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.TRUNCATED)
    }

    @Test
    fun `rejects bytes that are not zstd`() {
        val result = KrpReplayValidator.validate(byteArrayOf(1, 2, 3, 4), identity)

        assertRejected(result, KrpRejectReason.DECODE)
    }

    @Test
    fun `rejects a truncated zstd frame whose header still declares a content size`() {
        val compressed = KrpFixtures.compress(identity.steamId, identity.mapName, 3, 1)
        val truncated = compressed.copyOf(compressed.size - 1)

        val result = KrpReplayValidator.validate(truncated, identity)

        assertRejected(result, KrpRejectReason.DECODE)
    }

    @Test
    fun `v2 counts the last timestamp byte in a delta and ignores mask padding`() {
        val key = KrpFixtures.body(identity.steamId, identity.mapName, 3, 1, version = 2L)
        val header = java.nio.ByteBuffer.wrap(key.copyOf(256)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.putInt(173, 2).putInt(177, 32).putInt(181, 125)
        val masks = java.nio.ByteBuffer.allocate(32).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(-1L).putLong(0L).putLong(-1L).putLong(1L shl 59)
        val compressed = Zstd.compress(header.array() + byteArrayOf(2, 1) + masks.array() + ByteArray(125))

        val result = KrpReplayValidator.validate(compressed, identity)

        assertIs<KrpValidation.Accepted>(result)
    }

    @Test
    fun `v2 rejects a section size that omits the appended frame bytes`() {
        val compressed = KrpFixtures.compress(identity.steamId, identity.mapName, 3, 1, version = 2L, sizeData = 112)

        val result = KrpReplayValidator.validate(compressed, identity)

        assertRejected(result, KrpRejectReason.SECTIONS)
    }

    @Test
    fun `v2 reads optional community text only from a matching replay`() {
        val cases = listOf(
            "a".repeat(23).encodeToByteArray() to "a".repeat(23),
            "  Café 雪  ".encodeToByteArray() to "Café 雪",
            "KZ\u0000unused".encodeToByteArray() to "KZ",
            "  ".encodeToByteArray() to null,
            "KZ\n".encodeToByteArray() to null,
            byteArrayOf(0xc3.toByte()) to null,
            ByteArray(24) { 65 } to null,
        )
        for ((community, expected) in cases) {
            val compressed = KrpFixtures.compress(identity.steamId, identity.mapName, 3, 1, version = 2L, community = community)

            val result = KrpReplayValidator.validate(compressed, identity)

            assertEquals(expected, assertIs<KrpValidation.Accepted>(result).communityName)
        }
    }

    @Test
    fun `v1 reserved bytes do not identify a community`() {
        val compressed = KrpFixtures.compress(identity.steamId, identity.mapName, 3, 1, community = "unused".encodeToByteArray())

        val result = KrpReplayValidator.validate(compressed, identity)

        assertEquals(null, assertIs<KrpValidation.Accepted>(result).communityName)
    }

    private fun assertRejected(result: KrpValidation, reason: String) {
        val rejected = assertIs<KrpValidation.Rejected>(result)
        assertEquals(reason, rejected.reason)
    }
}
