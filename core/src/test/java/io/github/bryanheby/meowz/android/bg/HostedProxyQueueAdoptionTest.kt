package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedProxyQueueAdoptionTest {
    private class Queue {
        val receipt = HostedProxyQueueAdoption()
        var closed = 0
    }

    private val staging = HostedProxyQueueStaging(Queue::receipt, { it.closed++ })

    @Test fun stagingDoesNotPublishAnInstalledQueue() = runTest {
        val queue = Queue()
        assertTrue(staging.stage(queue) {})
        assertNull(queue.receipt.await(1))
        assertEquals(0, queue.closed)

        staging.adopt {
            assertTrue(it === queue)
            true
        }
        assertEquals(true, queue.receipt.await(1))
        // Once adopted, cancellation cannot close the descriptor the reader uses.
        assertTrue(staging.cancel(queue))
        assertEquals(0, queue.closed)
    }

    @Test fun anUnadoptedTimeoutCanBeReclaimedWithoutTouchingTheNextQueue() = runTest {
        val old = Queue()
        val next = Queue()
        assertTrue(staging.stage(old) {})
        assertNull(old.receipt.await(1))
        assertFalse(staging.cancel(old))
        assertEquals(false, old.receipt.await(1))
        assertEquals(1, old.closed)

        assertTrue(staging.stage(next) {})
        assertFalse(staging.cancel(old))
        staging.adopt {
            assertTrue(it === next)
            true
        }
        assertEquals(true, next.receipt.await(1))
        assertEquals(0, next.closed)
    }

    @Test fun retirementAndChangedGenerationRejectAndCloseUnadoptedDescriptors() = runTest {
        val retired = Queue()
        assertTrue(staging.stage(retired) {})
        staging.rejectPending()
        staging.adopt { error("Retired staging must not install") }
        assertEquals(false, retired.receipt.await(1))
        assertEquals(1, retired.closed)

        val stale = Queue()
        assertTrue(staging.stage(stale) {})
        staging.adopt { false }
        assertEquals(false, stale.receipt.await(1))
        assertEquals(1, stale.closed)
    }

    @Test fun failedSignalLeavesOwnershipWithCallerAndDoesNotBlockAReplacement() = runTest {
        val queue = Queue()
        assertFalse(staging.stage(queue) { error("Fake pipe failure") })
        assertNull(queue.receipt.result)
        assertEquals(0, queue.closed)
        val next = Queue()
        assertTrue(staging.stage(next) {})
        assertFalse(staging.stage(queue) {})
        staging.adopt {
            assertTrue(it === next)
            true
        }
        assertEquals(true, next.receipt.await(1))
    }

    @Test fun cancellationOfTheAwaiterDoesNotSilentlyCancelAnAdoptedQueue() = runTest {
        val queue = Queue()
        assertTrue(staging.stage(queue) {})
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { queue.receipt.await(1_000) }
        awaiting.cancelAndJoin()
        staging.adopt { true }
        assertTrue(staging.cancel(queue))
        assertEquals(true, queue.receipt.await(1))
        assertEquals(0, queue.closed)
    }

    @Test fun anInstallationExceptionRejectsTheReceiptAndReleasesTheStagingSlot() = runTest {
        val queue = Queue()
        assertTrue(staging.stage(queue) {})
        assertTrue(runCatching { staging.adopt { error("Fake installation failure") } }.isFailure)
        assertEquals(false, queue.receipt.await(1))
        assertEquals(1, queue.closed)
        assertTrue(staging.stage(Queue()) {})
        staging.rejectPending()
    }
}
