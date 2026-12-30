package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.rusttier.android.ui.ConnectionState

class HostedRouteFailureStateTest {
    @Test fun exactKnownReasonSurvivesRepeatedOfflineSnapshotsUntilNextAttemptOrSuccess() {
        val state = HostedRouteFailureState()
        assertEquals("native_installation_rejected", state.remember("native_installation_rejected"))
        repeat(3) {
            val snapshot = state.decorateOffline(ConnectionState()) { "Failed ($it)" }
            assertEquals("DISCONNECTED", snapshot.status)
            assertEquals("Failed (native_installation_rejected)", snapshot.error)
        }
        val pending = ConnectionState(status = "CONNECTING", selectedProfiles = setOf("test"))
        assertEquals(pending, state.decorateOffline(pending) { it })
        state.clear()
        assertNull(state.decorateOffline(ConnectionState()) { it }.error)
    }

    @Test fun diagnosticIncludesOnlyFixedChannelBooleans() {
        val state = HostedRouteFailureState()
        val mode = HostedVpnModeState(5, false, true, false, false, "Rejected", null,
            "native_route_ack_rejected", proxyAppPolicy = "secret-app-policy")
        assertEquals("native_route_ack_rejected; proxy=0/0; rt=1/0",
            state.remember("native_route_ack_rejected", mode))
        assertEquals("native_route_ack_rejected; proxy=0/0; rt=1/0",
            state.decorateOffline(ConnectionState()) { it }.error)
    }

    @Test fun arbitraryInputCanNeverBeShownAsDiagnosticCode() {
        val state = HostedRouteFailureState()
        assertEquals("unknown_route_failure", state.remember("secret payload=https://example.test/secret"))
        assertEquals("unknown_route_failure", state.decorateOffline(ConnectionState()) { it }.error)
        for (reason in listOf("rusttier_app_rules_need_direct", "review_expired", "physical_changed",
            "android_vpn_permission", "route_install_failed", "rusttier_address_lan_conflict")) {
            assertEquals(reason, state.remember(reason))
            assertEquals(reason, state.decorateOffline(ConnectionState()) { it }.error)
        }
    }
}
