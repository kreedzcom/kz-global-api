package kz.global.api.auth

import kz.global.api.db.tables.GameServersTable
import kz.global.api.support.TestDatabase
import kz.global.api.util.toHex
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import kotlin.test.*

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GameServerAuthTest {

    @BeforeAll
    fun setupClass() {
        TestDatabase.connect()
    }

    @BeforeEach
    fun clean() {
        TestDatabase.truncateAll()
    }

    @Test
    fun `valid 16-byte key for active server returns server id`() = runTest {
        val key = ByteArray(16) { it.toByte() }
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "auth-server"
                it[accessKey] = key
            }[GameServersTable.id]
        }

        val result = resolveGameServerToken(key.toHex(), "127.0.0.1")

        assertEquals(serverId, result)
    }

    @Test
    fun `established peers follow allowlist updates`() = runTest {
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "live-policy"
                it[accessKey] = ByteArray(16)
            }[GameServersTable.id]
        }
        val unrestricted = sessionAccess(serverId, "127.0.0.1")

        transaction {
            GameServersTable.update({ GameServersTable.id eq serverId }) { it[allowedIps] = "127.0.0.2" }
        }

        assertEquals(SessionAccess.ALLOWED, unrestricted)
        assertEquals(SessionAccess.IP_DENIED, sessionAccess(serverId, "127.0.0.1"))
        assertEquals(SessionAccess.ALLOWED, sessionAccess(serverId, "127.0.0.2"))
    }

    @Test
    fun `valid key updates last_connected_at`() = runTest {
        val key = ByteArray(16) { (it + 10).toByte() }
        val serverId = transaction {
            GameServersTable.insert {
                it[name] = "auth-server-ts"
                it[accessKey] = key
            }[GameServersTable.id]
        }

        resolveGameServerToken(key.toHex(), "127.0.0.1")

        val lastConnected = transaction {
            GameServersTable.selectAll()
                .where { GameServersTable.id eq serverId }
                .single()[GameServersTable.lastConnectedAt]
        }
        assertNotNull(lastConnected)
    }

    @Test
    fun `returns null for non-hex string`() = runTest {
        val result = resolveGameServerToken("not-valid-hex!!!", "127.0.0.1")

        assertNull(result)
    }

    @Test
    fun `returns null for odd-length hex string`() = runTest {
        val result = resolveGameServerToken("abc", "127.0.0.1")

        assertNull(result)
    }

    @Test
    fun `returns null when key hex decodes to fewer than 16 bytes`() = runTest {
        val shortKey = ByteArray(8) { it.toByte() }.toHex()

        val result = resolveGameServerToken(shortKey, "127.0.0.1")

        assertNull(result)
    }

    @Test
    fun `returns null when key hex decodes to more than 16 bytes`() = runTest {
        val longKey = ByteArray(32) { it.toByte() }.toHex()

        val result = resolveGameServerToken(longKey, "127.0.0.1")

        assertNull(result)
    }

    @Test
    fun `returns null when no server matches the key`() = runTest {
        val unknownKey = ByteArray(16) { 0xFF.toByte() }.toHex()

        val result = resolveGameServerToken(unknownKey, "127.0.0.1")

        assertNull(result)
    }

    @Test
    fun `returns null for inactive server even with correct key`() = runTest {
        val key = ByteArray(16) { (it + 5).toByte() }
        transaction {
            GameServersTable.insert {
                it[name] = "inactive-server"
                it[accessKey] = key
                it[active] = false
            }
        }

        val result = resolveGameServerToken(key.toHex(), "127.0.0.1")

        assertNull(result)
    }

    @Test
    fun `two servers with different keys resolve independently`() = runTest {
        val key1 = ByteArray(16) { it.toByte() }
        val key2 = ByteArray(16) { (it + 100).toByte() }
        val id1 = transaction {
            GameServersTable.insert {
                it[name] = "server-1"
                it[accessKey] = key1
            }[GameServersTable.id]
        }
        val id2 = transaction {
            GameServersTable.insert {
                it[name] = "server-2"
                it[accessKey] = key2
            }[GameServersTable.id]
        }

        assertEquals(id1, resolveGameServerToken(key1.toHex(), "127.0.0.1"))
        assertEquals(id2, resolveGameServerToken(key2.toHex(), "127.0.0.1"))
    }

    @Test
    fun `returns null when client IP is not in allowed_ips`() = runTest {
        val key = ByteArray(16) { 0x42 }
        transaction {
            GameServersTable.insert {
                it[name] = "ip-restricted"
                it[accessKey] = key
                it[allowedIps] = "203.0.113.10"
            }
        }

        assertNull(resolveGameServerToken(key.toHex(), "127.0.0.1"))
        assertNotNull(resolveGameServerToken(key.toHex(), "203.0.113.10"))
    }
}
