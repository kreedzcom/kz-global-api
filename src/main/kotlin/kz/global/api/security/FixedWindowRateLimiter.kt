package kz.global.api.security

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

class FixedWindowRateLimiter(window: Duration, maxRequests: Int, clock: Clock = Clock.System) {
    private val budget = ByteBudgetRateLimiter(window, maxRequests.toLong(), clock)

    fun tryAcquire(key: String): Boolean = budget.tryAcquire(key, 1)
    fun reset(key: String) = budget.reset(key)
    fun evictExpired() = budget.evictExpired()
}

class ByteBudgetRateLimiter(
    private val window: Duration,
    private val maxBytes: Long,
    private val clock: Clock = Clock.System,
) {
    private data class Budget(val start: Instant, var consumed: Long = 0, var exceeded: Boolean = false)

    private val budgets = ConcurrentHashMap<String, Budget>()

    fun tryAcquire(key: String, bytes: Int): Boolean {
        if (bytes <= 0) return true
        var allowed = false
        budgets.compute(key) { _, current ->
            val now = clock.now()
            val budget = if (current == null || now - current.start >= window) Budget(now) else current
            allowed = !budget.exceeded && bytes <= maxBytes - budget.consumed
            if (allowed) budget.consumed += bytes else budget.exceeded = true
            budget
        }
        return allowed
    }

    fun reset(key: String) {
        budgets.remove(key)
    }

    fun evictExpired(): Int {
        var removed = 0
        for (key in budgets.keys) {
            budgets.computeIfPresent(key) { _, current ->
                if (clock.now() - current.start >= window) {
                    removed++
                    null
                } else current
            }
        }
        return removed
    }
}
