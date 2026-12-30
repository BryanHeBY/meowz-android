package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostedInstallationAcknowledgementTest {
    @Test fun freshOfferMustAcknowledgeRouteBeforeTransport() {
        val events = mutableListOf<String>()
        var installed = false
        assertNull(acknowledgeHostedInstallation(
            currentFailure = { null },
            acknowledgeRoute = { events += "route"; installed = true; true },
            acknowledgeTransport = { events += "transport"; installed },
        ))
        assertEquals(listOf("route", "transport"), events)
    }

    @Test fun routeFailureMustNotAttemptTransport() {
        assertEquals("native_route_ack_rejected", acknowledgeHostedInstallation(
            currentFailure = { null },
            acknowledgeRoute = { false },
            acknowledgeTransport = { error("must not attempt transport") },
        ))
        assertEquals("native_route_ack_rejected", acknowledgeHostedInstallation(
            currentFailure = { null },
            acknowledgeRoute = { error("route proof failure") },
            acknowledgeTransport = { error("must not attempt transport") },
        ))
    }

    @Test fun transportFailureRemainsDistinctForRollback() {
        assertEquals("native_installation_rejected", acknowledgeHostedInstallation(
            currentFailure = { null }, acknowledgeRoute = { true }, acknowledgeTransport = { false },
        ))
    }

    @Test fun staleOfferOrUnderlayNeverAdvancesToTheNextPhase() {
        for (reason in listOf("review_expired", "physical_changed", "superseded")) {
            var failure: String? = reason
            assertEquals(reason, acknowledgeHostedInstallation(
                currentFailure = { failure },
                acknowledgeRoute = { error("stale offer must not be admitted") },
                acknowledgeTransport = { error("stale offer must not be bound") },
            ))
            failure = null
            assertEquals(reason, acknowledgeHostedInstallation(
                currentFailure = { failure },
                acknowledgeRoute = { failure = reason; true },
                acknowledgeTransport = { error("stale offer must not be bound") },
            ))
            failure = null
            assertEquals(reason, acknowledgeHostedInstallation(
                currentFailure = { failure },
                acknowledgeRoute = { true },
                acknowledgeTransport = { failure = reason; true },
            ))
        }
    }
}
