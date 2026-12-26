package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.delay

internal enum class StockTunRecoveryStep {
    Restored,
    RetryableFailed,
    RetirementPending,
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
            when (val step = rebuild()) {
                StockTunRecoveryStep.Restored -> {
                    if (!isCurrent()) return StockTunRecoveryOutcome.Aborted
                    budget.restored()
                    return StockTunRecoveryOutcome.Restored
                }
                StockTunRecoveryStep.RetirementUnconfirmed ->
                    return StockTunRecoveryOutcome.RetirementUnconfirmed
                StockTunRecoveryStep.Aborted -> return StockTunRecoveryOutcome.Aborted
                StockTunRecoveryStep.RetirementPending, StockTunRecoveryStep.RetryableFailed -> {
                    if (!isCurrent()) return StockTunRecoveryOutcome.Aborted
                    if (attempt >= budget.maxAttempts) return if (step == StockTunRecoveryStep.RetirementPending) {
                        StockTunRecoveryOutcome.RetirementUnconfirmed
                    } else StockTunRecoveryOutcome.Exhausted
                    val backoffMs = baseBackoffMs * (1L shl (attempt - 1).coerceAtMost(3))
                    if (backoffMs > 0L) delay(backoffMs)
                }
            }
        }
        return StockTunRecoveryOutcome.Aborted
    }
}

/** One attempt under the service TUN mutex. A refused stop retains the FD and
 * consumes the same bounded retry budget as an unsuccessful establishment. */
internal suspend fun rebuildStockTunStep(
    isCurrent: () -> Boolean,
    retire: suspend () -> Boolean,
    attach: suspend () -> Unit,
    ownsReader: () -> Boolean,
    publish: () -> Unit,
): StockTunRecoveryStep {
    if (!isCurrent()) return StockTunRecoveryStep.Aborted
    if (!retire()) return StockTunRecoveryStep.RetirementPending
    if (!isCurrent()) return StockTunRecoveryStep.Aborted
    try {
        attach()
    } catch (canceled: kotlinx.coroutines.CancellationException) {
        retire()
        throw canceled
    } catch (_: Exception) {
        return if (retire()) StockTunRecoveryStep.RetryableFailed else StockTunRecoveryStep.RetirementPending
    }
    if (!ownsReader() || !isCurrent()) {
        val stopped = retire()
        return when {
            !isCurrent() && !stopped -> StockTunRecoveryStep.RetirementUnconfirmed
            !isCurrent() -> StockTunRecoveryStep.Aborted
            !stopped -> StockTunRecoveryStep.RetirementPending
            else -> StockTunRecoveryStep.RetryableFailed
        }
    }
    publish()
    return StockTunRecoveryStep.Restored
}
