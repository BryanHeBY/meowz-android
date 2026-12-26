package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedNetworkSwitchTest {
    private val exited = HostedVpnModeState(9, true, false, true, false, "Applied", null, null)
    private val active = exited.copy(generation = 8, actualRustTier = true, desiredRustTier = true)
    private val session = VpnLifecycle(ServiceState.Connected, binding = 3L, runId = "run-a")
    private val lifecycle = MutableStateFlow(session)
    private val hosted = MutableStateFlow<HostedVpnModeState?>(active)
    private var leaves = 0

    private suspend fun awaitSwitch(same: Boolean = false, accepted: Boolean = true) =
        awaitRustTierSwitch(lifecycle, hosted, sameTarget = { same }, leave = { leaves++; accepted })

    @Test fun onlyConfirmedNewExitPermitsTheNextJoin() {
        assertTrue(exited.confirmsRustTierExit(8))
        assertFalse(null.confirmsRustTierExit(8))
        assertFalse(exited.confirmsRustTierExit(9))
        listOf(exited.copy(actualRustTier = true), exited.copy(desiredRustTier = true),
            exited.copy(phase = "HandingOff"), exited.copy(phase = "Rejected"), exited.copy(phase = "Unknown"),
            exited.copy(phase = "Revoked"), exited.copy(phase = "Idle"),
            exited.copy(systemFailure = "retirement_unconfirmed"), exited.copy(recoveringRustTierNetwork = "a"))
            .forEach { assertFalse(it.confirmsRustTierExit(8)) }
    }

    @Test fun firstBindAndConfirmedStoppedPermitColdStartWithoutSubmittingLeave() = runTest {
        lifecycle.value = VpnLifecycle()
        hosted.value = null
        val pending = async { awaitSwitch() }
        delay(1)
        assertFalse(pending.isCompleted)
        lifecycle.value = VpnLifecycle(ServiceState.Stopped, binding = 1L)
        assertTrue(pending.await())
        assertEquals(0, leaves)
    }

    @Test fun unknownAndHandingOffCannotBypassExitWithBothFlagsClear() = runTest {
        for (phase in listOf("Unknown", "HandingOff", "Revoked")) {
            hosted.value = exited.copy(phase = phase)
            assertFalse(awaitSwitch(same = true))
        }
        hosted.value = null
        assertFalse(awaitSwitch())
        assertEquals(0, leaves)
    }

    @Test fun existingHandoffCanFinishWithoutASecondLeave() = runTest {
        hosted.value = exited.copy(phase = "HandingOff")
        val waiting = async { awaitSwitch() }
        delay(1)
        assertFalse(waiting.isCompleted)
        hosted.value = exited
        assertTrue(waiting.await())
        assertEquals(0, leaves)
    }

    @Test fun survivingProxyWaitsForANewerAppliedExit() = runTest {
        val waiting = async { awaitSwitch() }
        delay(1)
        assertEquals(1, leaves)
        hosted.value = exited.copy(generation = 8)
        delay(1)
        assertFalse(waiting.isCompleted)
        hosted.value = exited.copy(phase = "HandingOff")
        delay(1)
        assertFalse(waiting.isCompleted)
        hosted.value = exited
        assertTrue(waiting.await())
        assertEquals(1, leaves)
    }

    @Test fun rtOnlyCanConflateAppliedButMustFinishStopping() = runTest {
        hosted.value = active.copy(actualProxy = false, desiredProxy = false)
        val waiting = async { awaitSwitch() }
        delay(1)
        lifecycle.value = session.copy(state = ServiceState.Stopping)
        hosted.value = exited.copy(actualProxy = false, desiredProxy = false, phase = "Revoked")
        delay(1)
        assertFalse(waiting.isCompleted)
        lifecycle.value = session.copy(state = ServiceState.Stopped, runId = null)
        assertTrue(waiting.await())
        assertEquals(1, leaves)
    }

    @Test fun newBindingOrRunCannotAcknowledgeThePreviousLeave() = runTest {
        for (replacement in listOf(session.copy(binding = 4), session.copy(runId = "run-b"), VpnLifecycle())) {
            lifecycle.value = session
            hosted.value = active
            val waiting = async { awaitSwitch() }
            delay(1)
            lifecycle.value = replacement
            hosted.value = exited
            assertFalse(waiting.await())
        }
    }

    @Test fun deniedAndExpiredLeavesNeverResumeOnALateExit() = runTest {
        assertFalse(awaitSwitch(accepted = false))
        val waiting = async { awaitSwitch() }
        delay(5_001)
        assertTrue(waiting.isCompleted)
        hosted.value = exited
        assertFalse(waiting.await())
        assertEquals(2, leaves)
    }

    @Test fun sameConfirmedTargetIsNotTornDown() = runTest {
        assertTrue(awaitSwitch(same = true))
        assertEquals(0, leaves)
    }
}
