package io.github.bryanheby.meowz.android.ui.screens.home

import io.github.bryanheby.meowz.android.BuildConfig
import io.github.bryanheby.meowz.android.vpn.ServiceState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeForwardingTest {
    @Test
    fun `only a connected profiled session with ZeroTier can pause proxy forwarding`() {
        val connected = HomeUiState(state = ServiceState.Connected, hasProfile = true, overlayForwarding = true)
        assertEquals(BuildConfig.ZEROTIER, connected.showProxyForwarding)
        assertEquals(BuildConfig.ZEROTIER, connected.canToggleProxyForwarding)
        assertEquals(BuildConfig.ZEROTIER, connected.copy(proxyForwarding = false).canToggleProxyForwarding)
        assertFalse(connected.copy(forwardingChangePending = true).canToggleProxyForwarding)
        assertFalse(connected.copy(overlayForwarding = false).canToggleProxyForwarding)
        assertFalse(connected.copy(hasProfile = false).showProxyForwarding)
        assertFalse(connected.copy(state = ServiceState.Stopping).showProxyForwarding)
    }
}
