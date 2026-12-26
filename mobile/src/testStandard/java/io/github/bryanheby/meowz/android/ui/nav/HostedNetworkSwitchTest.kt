package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedNetworkSwitchTest {
    private val exited = HostedVpnModeState(9, true, false, true, false, "Applied", null, null)

    @Test fun onlyConfirmedNewExitPermitsTheNextJoin() {
        assertTrue(exited.confirmsRustTierExit(8))
        assertFalse(null.confirmsRustTierExit(8))
        assertFalse(exited.confirmsRustTierExit(9))
        listOf(exited.copy(actualRustTier = true), exited.copy(desiredRustTier = true),
            exited.copy(phase = "HandingOff"), exited.copy(phase = "Rejected"),
            exited.copy(systemFailure = "retirement_unconfirmed"), exited.copy(recoveringRustTierNetwork = "a"))
            .forEach { assertFalse(it.confirmsRustTierExit(8)) }
    }
}
