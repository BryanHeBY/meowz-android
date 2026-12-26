package org.rusttier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedPortResumeTest {
    private val request = HostedServiceForwardingRequest(
        HostedServiceForwardingOwnerId(), 1, 3, 4, emptyList(),
    )

    @Test
    fun lateWithdrawalOnlySettlesAfterTheActorReservationIsReleased() {
        val old = HostedPortAttemptState(4)
        val gate = HostedPortResumeGate<String>()
        assertTrue(gate.claim(2, current = true))
        assertTrue(old.stop(null))
        old.observe(
            HostedServiceForwardingReceipt(request, HostedServiceApplicationState.Applied, HostedServiceCleanupState.None),
            reservationReleased = false,
        )
        assertEquals(HostedPortControlState.WithdrawalPending, old.observation().state)
        assertFalse(old.settled)
        val withdrawn = HostedServiceForwardingReceipt(
            request, HostedServiceApplicationState.Disabled, HostedServiceCleanupState.Withdrawn,
        )
        old.observe(withdrawn, reservationReleased = false)
        assertFalse(old.settled)
        assertFalse(gate.claim(2, current = true))

        old.observe(withdrawn, reservationReleased = true)
        assertTrue(old.settled)
        assertEquals(HostedPortControlState.Withdrawn, old.observation().state)
    }

    @Test
    fun aWaitingScreenCannotSettleOrCancelRetirementByTimingOut() = kotlinx.coroutines.test.runTest {
        val old = HostedPortAttemptState(4)
        assertFalse(old.awaitRetirement(10))
        old.stop(null)
        assertFalse(old.awaitRetirement(10))
        val withdrawn = HostedServiceForwardingReceipt(
            request, HostedServiceApplicationState.Disabled, HostedServiceCleanupState.Withdrawn,
        )
        old.observe(withdrawn, reservationReleased = false)
        assertFalse(old.awaitRetirement(10))
        old.observe(withdrawn, reservationReleased = true)
        assertTrue(old.awaitRetirement(10))
    }

    @Test
    fun preparationFailureSettlesImmediately() {
        val old = HostedPortAttemptState(4)
        assertFalse(old.settled)
        old.preparationFailed("binding_unconfirmed")
        assertTrue(old.settled)
        assertEquals(HostedPortControlState.Disabled, old.observation().state)
        assertEquals("binding_unconfirmed", old.observation().issue)
    }

    @Test
    fun deferredResumeSurvivesReaderReleasedAfterWithdrawnAndSupersedesOlderGen() {
        val gate = HostedPortResumeGate<String>()
        // Gen 2 claimed while prior attempt is still retiring (Withdrawn not yet settled).
        assertTrue(gate.claim(2, current = true))
        assertNull(gate.deferWhileBusy(2, "gen-2"))
        // Duplicate resume for gen 2 must stay deduplicated.
        assertFalse(gate.claim(2, current = true))
        // Once old attempt settles, gen 2 gets its one deferred retry.
        assertEquals("gen-2", gate.takeDeferred(2))
        assertNull(gate.takeDeferred(2))

        // Rapid 2-gen switch: gen 3 supersedes deferred gen 2; stale gen 2 lookup must NOT wipe gen 3.
        assertNull(gate.deferWhileBusy(2, "gen-2-retry"))
        assertTrue(gate.claim(3, current = true))
        assertEquals("gen-2-stale", gate.deferWhileBusy(2, "gen-2-stale"))
        assertEquals("gen-2-retry", gate.deferWhileBusy(3, "gen-3"))
        assertNull(gate.takeDeferred(2))
        assertEquals(3L to "gen-3", gate.takeAnyDeferred())
        assertNull(gate.takeAnyDeferred())

        // Stop / revoke cancels pending resume and returns its payload for completion.
        assertTrue(gate.claim(4, current = true))
        assertNull(gate.deferWhileBusy(4, "gen-4"))
        assertEquals("gen-4", gate.cancelDeferred())
        assertNull(gate.takeAnyDeferred())
    }
}
