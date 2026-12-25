package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.delay

internal enum class StockTunRecoveryStep {
    Restored,
    RetryableFailed,
    RetirementUnconfirmed,
    Aborted,
}

internal enum class StockTunRecoveryOutcome {
    Restored,
    Exhausted,
    RetirementUnconfirmed,
    Aborted,
}

/**
 * Bounded exponential-backoff recovery coordinator for unexpected native TUN
 * exits in standard (non-hosted) VPN mode.
 */
internal class StockTunRecovery(
    val attachment: Long,
    private val budget: Budget = Budget(),
    private val baseBackoffMs: Long = 300L,
) {
    /** Owned by one engine run so rapid repeated exits share one bounded budget. */
    class Budget(
        internal val maxAttempts: Int = 3,
        private val healthyWindowMs: Long = 30_000L,
        private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ) {
        private var attempts = 0
        private var restoredAt: Long? = null

        internal fun beginRecovery() {
            if (restoredAt?.let { nowMillis() - it >= healthyWindowMs } == true) {
                attempts = 0
            }
            restoredAt = null
        }

        internal fun reserveAttempt(): Int? {
            if (attempts >= maxAttempts) return null
            return ++attempts
        }

        internal fun restored() {
            restoredAt = nowMillis()
        }
    }

    fun handlesFailure(attachment: Long): Boolean = this.attachment == attachment

    suspend fun run(
        isCurrent: () -> Boolean,
        rebuild: suspend () -> StockTunRecoveryStep,
    ): StockTunRecoveryOutcome {
        if (!isCurrent()) return StockTunRecoveryOutcome.Aborted
        budget.beginRecovery()
        while (isCurrent()) {
            val attempt = budget.reserveAttempt() ?: return StockTunRecoveryOutcome.Exhausted
            when (rebuild()) {
                StockTunRecoveryStep.Restored -> {
                    if (isCurrent()) budget.restored()
                    return StockTunRecoveryOutcome.Restored
                }
                StockTunRecoveryStep.RetirementUnconfirmed ->
                    return StockTunRecoveryOutcome.RetirementUnconfirmed
                StockTunRecoveryStep.Aborted -> return StockTunRecoveryOutcome.Aborted
                StockTunRecoveryStep.RetryableFailed -> {
                    if (!isCurrent()) return StockTunRecoveryOutcome.Aborted
                    if (attempt >= budget.maxAttempts) return StockTunRecoveryOutcome.Exhausted
                    val backoffMs = baseBackoffMs * (1L shl (attempt - 1).coerceAtMost(3))
                    if (backoffMs > 0L) delay(backoffMs)
                }
            }
        }
        return StockTunRecoveryOutcome.Aborted
    }
}
