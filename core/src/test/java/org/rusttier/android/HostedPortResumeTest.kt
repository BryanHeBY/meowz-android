package org.rusttier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedPortResumeTest {
    private val request = HostedServiceForwardingRequest(
        HostedServiceForwardingOwnerId(), 1, 3, 4, emptyList(),
    )

    @Test
    fun lateWithdrawalOnlySettlesAfterTheActorReservationIsReleased() {
        val old = HostedPortAttemptState(4)
        val gate = HostedPortResumeGate()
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
    fun preparationFailureSettlesImmediately() {
        val old = HostedPortAttemptState(4)
        assertFalse(old.settled)
        old.preparationFailed("binding_unconfirmed")
        assertTrue(old.settled)
        assertEquals(HostedPortControlState.Disabled, old.observation().state)
        assertEquals("binding_unconfirmed", old.observation().issue)
    }
}
