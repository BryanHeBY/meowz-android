package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StockTunRecoveryTest {
    @Test
    fun recoversAfterTransientFailureWithBackoff() = runTest {
        val attemptTimes = mutableListOf<Long>()
        val outcome = StockTunRecovery(attachment = 1L, baseBackoffMs = 300L).run(
            isCurrent = { true },
        ) {
            attemptTimes += testScheduler.currentTime
            if (attemptTimes.size == 1) StockTunRecoveryStep.RetryableFailed
            else StockTunRecoveryStep.Restored
        }
        assertEquals(StockTunRecoveryOutcome.Restored, outcome)
        assertEquals(listOf(0L, 300L), attemptTimes)
    }

    @Test
    fun exhaustsAfterThreePersistentFailuresWithExponentialBackoff() = runTest {
        val attemptTimes = mutableListOf<Long>()
        val outcome = StockTunRecovery(attachment = 1L, baseBackoffMs = 300L).run(
            isCurrent = { true },
        ) {
            attemptTimes += testScheduler.currentTime
            StockTunRecoveryStep.RetryableFailed
        }
        assertEquals(StockTunRecoveryOutcome.Exhausted, outcome)
        assertEquals(listOf(0L, 300L, 900L), attemptTimes)
    }

    @Test
    fun failsClosedImmediatelyOnUnconfirmedRetirement() = runTest {
        var attempts = 0
        val outcome = StockTunRecovery(attachment = 1L, baseBackoffMs = 300L).run(
            isCurrent = { true },
        ) {
            attempts++
            StockTunRecoveryStep.RetirementUnconfirmed
        }
        assertEquals(StockTunRecoveryOutcome.RetirementUnconfirmed, outcome)
        assertEquals(1, attempts)
    }

    @Test
    fun abortsImmediatelyWhenNoLongerCurrentDuringBackoff() = runTest {
        var current = true
        var attempts = 0
        val pending = async {
            StockTunRecovery(attachment = 1L, baseBackoffMs = 300L).run(
                isCurrent = { current },
            ) {
                attempts++
                StockTunRecoveryStep.RetryableFailed
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        current = false
        advanceTimeBy(300L)
        assertEquals(StockTunRecoveryOutcome.Aborted, pending.await())
        assertEquals(1, attempts)
    }

    @Test
    fun sharesBudgetWithinThirtySecondsAndReplenishesAfterHealthyInterval() = runTest {
        val budget = StockTunRecovery.Budget(nowMillis = { testScheduler.currentTime })
        repeat(3) { index ->
            assertEquals(
                StockTunRecoveryOutcome.Restored,
                StockTunRecovery(attachment = 1L + index, budget = budget).run(
                    isCurrent = { true },
                    rebuild = { StockTunRecoveryStep.Restored },
                ),
            )
            advanceTimeBy(29_999L)
        }
        assertEquals(
            StockTunRecoveryOutcome.Exhausted,
            StockTunRecovery(attachment = 4L, budget = budget).run(
                isCurrent = { true },
                rebuild = { error("exhausted budget must not rebuild") },
            ),
        )

        // Advance past 30s from the last restore: beginRecovery resets the budget.
        // Note: a failed recovery cleared restoredAt above, so verify replenish directly
        // on a fresh budget whose last restore was >= 30s ago.
        val healthyBudget = StockTunRecovery.Budget(nowMillis = { testScheduler.currentTime })
        repeat(3) { index ->
            assertEquals(
                StockTunRecoveryOutcome.Restored,
                StockTunRecovery(attachment = 10L + index, budget = healthyBudget).run(
                    isCurrent = { true },
                    rebuild = { StockTunRecoveryStep.Restored },
                ),
            )
        }
        advanceTimeBy(30_000L)
        var attempts = 0
        assertEquals(
            StockTunRecoveryOutcome.Restored,
            StockTunRecovery(attachment = 20L, budget = healthyBudget).run(
                isCurrent = { true },
                rebuild = {
                    if (++attempts < 3) StockTunRecoveryStep.RetryableFailed
                    else StockTunRecoveryStep.Restored
                },
            ),
        )
        assertEquals(3, attempts)
    }

    @Test
    fun deduplicatesRepeatedExitCallbacksForSameAttachment() {
        val recovery = StockTunRecovery(attachment = 42L)
        assertTrue(recovery.handlesFailure(42L))
        assertFalse(recovery.handlesFailure(43L))
    }
}
