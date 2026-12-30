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
        val rejectedRoutes = listOf<() -> Boolean>({ false }, { error("route proof failure") })
        for (acknowledgeRoute in rejectedRoutes) {
            var transportCalls = 0
            assertEquals("native_route_ack_rejected", acknowledgeHostedInstallation(
                currentFailure = { null },
                acknowledgeRoute = acknowledgeRoute,
                acknowledgeTransport = {
                    transportCalls++
                    true
                },
            ))
            assertEquals(0, transportCalls)
        }
    }

    @Test fun transportFailureRemainsDistinctForRollback() {
        assertEquals("native_installation_rejected", acknowledgeHostedInstallation(
            currentFailure = { null }, acknowledgeRoute = { true }, acknowledgeTransport = { false },
        ))
    }

    @Test fun staleOfferOrUnderlayNeverAdvancesToTheNextPhase() {
        for (reason in listOf("review_expired", "physical_changed", "superseded")) {
            var failure: String? = reason
            val events = mutableListOf<String>()
            assertEquals(reason, acknowledgeHostedInstallation(
                currentFailure = { failure },
                acknowledgeRoute = {
                    events += "route"
                    true
                },
                acknowledgeTransport = {
                    events += "transport"
                    true
                },
            ))
            assertEquals(emptyList<String>(), events)

            failure = null
            assertEquals(reason, acknowledgeHostedInstallation(
                currentFailure = { failure },
                acknowledgeRoute = {
                    events += "route"
                    failure = reason
                    true
                },
                acknowledgeTransport = {
                    events += "transport"
                    true
                },
            ))
            assertEquals(listOf("route"), events)

            events.clear()
            failure = null
            assertEquals(reason, acknowledgeHostedInstallation(
                currentFailure = { failure },
                acknowledgeRoute = {
                    events += "route"
                    true
                },
                acknowledgeTransport = {
                    events += "transport"
                    failure = reason
                    true
                },
            ))
            assertEquals(listOf("route", "transport"), events)
        }
    }
}
