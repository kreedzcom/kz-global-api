package kz.global.api.security

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class FixedWindowRateLimiterTest {

    @Test
    fun `tryAcquire allows up to max requests per window`() {
        val limiter = FixedWindowRateLimiter(1.minutes, 3)

        assertTrue(limiter.tryAcquire("key"))
        assertTrue(limiter.tryAcquire("key"))
        assertTrue(limiter.tryAcquire("key"))
        assertFalse(limiter.tryAcquire("key"))
    }

    @Test
    fun `sweep removes idle peers at the boundary and keeps renewed budgets`() {
        val clock = object : kotlin.time.Clock {
            var time = kotlin.time.Instant.fromEpochSeconds(0)
            override fun now() = time
        }
        val requests = FixedWindowRateLimiter(1.minutes, 1, clock)
        val bytes = ByteBudgetRateLimiter(1.minutes, 10, clock)
        for (peer in listOf("idle", "active")) {
            requests.tryAcquire(peer)
            bytes.tryAcquire(peer, 10)
        }

        clock.time += 1.minutes
        requests.tryAcquire("active")
        bytes.tryAcquire("active", 10)

        kotlin.test.assertEquals(1, requests.evictExpired())
        kotlin.test.assertEquals(1, bytes.evictExpired())
        assertFalse(requests.tryAcquire("active"))
        assertFalse(bytes.tryAcquire("active", 1))
    }

    @Test
    fun `concurrent sweep and renewal preserve each renewed request window`() {
        val clock = object : kotlin.time.Clock {
            var time = kotlin.time.Instant.fromEpochSeconds(0)
            override fun now() = time
        }
        val limiter = FixedWindowRateLimiter(1.minutes, 1, clock)
        val keys = (1..100).map { it.toString() }
        keys.forEach { limiter.tryAcquire(it) }
        clock.time += 1.minutes
        val start = java.util.concurrent.CyclicBarrier(2)

        val sweep = java.util.concurrent.CompletableFuture.runAsync {
            start.await()
            limiter.evictExpired()
        }
        start.await()
        val renewed = keys.map { limiter.tryAcquire(it) }
        sweep.join()

        assertTrue(renewed.all { it })
        assertTrue(keys.none { limiter.tryAcquire(it) })
    }

    @Test
    fun `parallel callers receive exactly the available budget`() {
        val requests = FixedWindowRateLimiter(1.minutes, 20)
        val bytes = ByteBudgetRateLimiter(1.minutes, 40)

        val admitted = java.util.stream.IntStream.range(0, 100).parallel().filter { requests.tryAcquire("peer") }.count()
        val admittedBytes = java.util.stream.IntStream.range(0, 100).parallel().filter { bytes.tryAcquire("peer", 2) }.count()

        kotlin.test.assertEquals(20L, admitted)
        kotlin.test.assertEquals(20L, admittedBytes)
    }

    @Test
    fun `different keys have independent limits`() {
        val limiter = FixedWindowRateLimiter(1.minutes, 1)

        assertTrue(limiter.tryAcquire("a"))
        assertFalse(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("b"))
    }

}
