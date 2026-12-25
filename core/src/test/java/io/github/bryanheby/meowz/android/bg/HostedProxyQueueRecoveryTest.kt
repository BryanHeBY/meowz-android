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
class HostedProxyQueueRecoveryTest {
    @Test
    fun aNewlyAdoptedReaderExitMustNotBeDeduplicatedAsTheOldFailure() {
        val recovery = HostedProxyQueueRecovery(10L)
        assertTrue(recovery.handlesFailure(10L, 10L))
        assertFalse(recovery.handlesFailure(11L, 10L))
        recovery.attachment = 11L
        assertFalse(recovery.handlesFailure(11L, null))
        assertTrue(recovery.handlesFailure(11L, 11L))
        assertFalse(recovery.handlesFailure(10L, 11L))
    }

    @Test fun offlineDoesNotUseAttemptsAndTheNextUsablePathRestoresTheQueue() = runTest {
        var path: Int? = null
        val attempts = mutableListOf<Int>()
        val result = async {
            HostedProxyQueueRecovery(7).run({ true }, { path }, { path }) {
                attempts += it
                true
            }
        }
        runCurrent()
        advanceTimeBy(20_000)
        assertTrue(attempts.isEmpty())
        assertFalse(result.isCompleted)
        path = 2
        advanceTimeBy(251)
        assertTrue(result.await())
        assertEquals(listOf(2), attempts)
    }

    @Test fun samePathCanRecoverAndTransientChangesDoNotSpendTheNewPathsBudget() = runTest {
        var path = 1
        val attempts = mutableListOf<Int>()
        val result = HostedProxyQueueRecovery(7).run({ true }, { path }, { path }) {
            attempts += it
            if (it == 1) {
                path = 2
                false
            } else attempts.count { it == 2 } == 3
        }
        assertTrue(result)
        assertEquals(listOf(1, 2, 2, 2), attempts)
    }

    @Test fun aStoppedQueueOnAnUnchangedNetworkCanRecover() = runTest {
        val wifi = "same-wifi"
        var attempts = 0
        val result = HostedProxyQueueRecovery(7).run({ true }, { wifi }, { wifi }) {
            assertEquals(wifi, it)
            ++attempts == 2
        }
        assertTrue(result)
        assertEquals(2, attempts)
    }

    @Test fun aPersistentFailureOnOneUsablePathHasABoundedTerminal() = runTest {
        var attempts = 0
        val result = HostedProxyQueueRecovery(7).run({ true }, { 1 }, { 1 }) {
            attempts++
            false
        }
        assertFalse(result)
        assertEquals(5, attempts)
    }

    @Test fun exponentialBackoffWaits250Then500Then1000Then2000AndRecoversOnFifthAttempt() = runTest {
        val attemptTimes = mutableListOf<Long>()
        val result = HostedProxyQueueRecovery(7).run({ true }, { 1 }, { 1 }) {
            attemptTimes += testScheduler.currentTime
            attemptTimes.size == 5
        }
        assertTrue(result)
        assertEquals(listOf(0L, 250L, 750L, 1_750L, 3_750L), attemptTimes)
    }

    @Test fun explicitOffOrReplacedInstallationEndsAnOfflineWaitWithoutReopening() = runTest {
        var current = true
        val result = async {
            HostedProxyQueueRecovery(7).run<Int>({ current }, { null }, { null }) {
                error("stale recovery must not open a queue")
            }
        }
        runCurrent()
        current = false
        advanceTimeBy(251)
        assertTrue(result.await())
    }

    @Test fun successfulReplacementDoesNotResetTheBudgetForAnotherImmediateExit() = runTest {
        val budget = HostedProxyQueueRecovery.Budget { testScheduler.currentTime }
        var attempts = 0
        repeat(5) { index ->
            val recovered = HostedProxyQueueRecovery(7L + index, budget).run({ true }, { 1 }, { 1 }) {
                attempts++
                true
            }
            assertTrue(recovered)
            advanceTimeBy(29_999)
        }

        assertFalse(HostedProxyQueueRecovery(12, budget).run({ true }, { 1 }, { 1 }) {
            error("same path exhausted its budget across replacements")
        })
        assertEquals(5, attempts)
    }

    @Test fun aQueueThatWasStableForThirtySecondsRestoresTheBudget() = runTest {
        val budget = HostedProxyQueueRecovery.Budget { testScheduler.currentTime }
        repeat(5) { index ->
            assertTrue(HostedProxyQueueRecovery(7L + index, budget).run({ true }, { 1 }, { 1 }) { true })
        }
        advanceTimeBy(30_000)

        var attempts = 0
        assertTrue(HostedProxyQueueRecovery(12, budget).run({ true }, { 1 }, { 1 }) {
            ++attempts == 5
        })
        assertEquals(5, attempts)
    }

    @Test fun timeSpentWaitingOfflineDoesNotResetAnExhaustedBudget() = runTest {
        val budget = HostedProxyQueueRecovery.Budget { testScheduler.currentTime }
        repeat(5) { index ->
            assertTrue(HostedProxyQueueRecovery(7L + index, budget).run({ true }, { 1 }, { 1 }) { true })
        }

        var path: Int? = null
        val result = async {
            HostedProxyQueueRecovery(12, budget).run({ true }, { path }, { path }) {
                error("offline waiting is not a healthy interval")
            }
        }
        runCurrent()
        advanceTimeBy(60_000)
        assertFalse(result.isCompleted)
        path = 1
        advanceTimeBy(251)
        assertFalse(result.await())
    }

    @Test fun aNewUsablePhysicalPathHasItsOwnBudget() = runTest {
        val budget = HostedProxyQueueRecovery.Budget { testScheduler.currentTime }
        repeat(5) { index ->
            assertTrue(HostedProxyQueueRecovery(7L + index, budget).run({ true }, { 1 }, { 1 }) { true })
        }

        var attempts = 0
        assertTrue(HostedProxyQueueRecovery(12, budget).run({ true }, { 2 }, { 2 }) {
            ++attempts == 5
        })
        assertEquals(5, attempts)
    }

    @Test fun aStalePathSnapshotCannotResetTheCurrentPathsBudget() = runTest {
        val budget = HostedProxyQueueRecovery.Budget { testScheduler.currentTime }
        repeat(5) { index ->
            assertTrue(HostedProxyQueueRecovery(7L + index, budget).run({ true }, { 1 }, { 1 }) { true })
        }
        var snapshots = 0
        assertFalse(HostedProxyQueueRecovery(12, budget).run({ true }, { if (snapshots++ == 0) 2 else 1 }, { 1 }) {
            error("only the actual current path can start a replacement")
        })
        assertEquals(2, snapshots)
    }

    @Test fun timeAfterAReplacementFailureIsNotAHealthyInterval() = runTest {
        val budget = HostedProxyQueueRecovery.Budget { testScheduler.currentTime }
        assertFalse(HostedProxyQueueRecovery(7, budget).run({ true }, { 1 }, { 1 }) { false })
        advanceTimeBy(30_000)
        assertFalse(HostedProxyQueueRecovery(8, budget).run({ true }, { 1 }, { 1 }) {
            error("a failed replacement must not replenish the budget")
        })
    }
}
