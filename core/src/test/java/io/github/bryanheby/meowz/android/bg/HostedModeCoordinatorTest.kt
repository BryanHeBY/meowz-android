package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Channel
import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Failure
import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Mode
import io.github.bryanheby.meowz.android.bg.HostedModeCoordinator.Phase
import org.junit.Assert.*
import org.junit.Test

class HostedModeCoordinatorTest {
    private val id = 9UL

    @Test fun independentReaderStatusRequiresActualInstallation() {
        val coordinator = HostedModeCoordinator()
        coordinator.requestProxy(true)
        val both = coordinator.requestRustTier(id)
        assertTrue(coordinator.installed(both, both.desired))
        coordinator.phase(both, Phase.Applied)
        assertEquals(Mode(rustTier = id), coordinator.readerMode(both.desired, false, true))
        assertEquals(Mode(proxy = true), coordinator.readerMode(both.desired, true, false))
        assertEquals(both.desired, coordinator.readerMode(both.desired, true, true))
        assertEquals(Mode(), coordinator.readerMode(Mode(proxy = true), true, true))
        coordinator.phase(both, Phase.HandingOff)
        assertEquals(Mode(), coordinator.readerMode(both.desired, true, true))
        coordinator.retirementUnconfirmed()
        assertEquals(Mode(), coordinator.readerMode(both.desired, true, true))
    }

    @Test fun eachSingleSideEdgeKeepsTheOtherIntent() {
        for (initial in listOf(Mode(), Mode(true), Mode(rustTier = id), Mode(true, id))) {
            for (channel in listOf(Channel.Proxy, Channel.RustTier)) {
                val coordinator = HostedModeCoordinator()
                coordinator.requestProxy(initial.proxy)
                coordinator.requestRustTier(initial.rustTier)
                assertTrue(coordinator.installed(coordinator.request, initial))
                val next = when (channel) {
                    Channel.Proxy -> coordinator.requestProxy(!initial.proxy)
                    else -> coordinator.requestRustTier(id.takeIf { initial.rustTier == null })
                }
                assertEquals(initial, coordinator.actual)
                assertEquals(
                    if (channel == Channel.Proxy) initial.copy(proxy = !initial.proxy)
                    else initial.copy(rustTier = id.takeIf { initial.rustTier == null }),
                    next.desired,
                )
                assertTrue(coordinator.installed(next, next.desired))
                coordinator.phase(next, Phase.Applied)
                assertEquals(Phase.Applied, coordinator.phase)
            }
        }
    }

    @Test fun lateApprovalAndFailureCannotChangeTheNewIntent() {
        val coordinator = HostedModeCoordinator()
        val first = coordinator.requestRustTier(id)
        val canceled = coordinator.requestRustTier(null)
        coordinator.phase(first, Phase.HandingOff)
        coordinator.reject(first, Failure(Channel.RustTier, "old"))
        assertFalse(coordinator.current(first))
        assertTrue(coordinator.current(canceled))
        assertNull(coordinator.rustTierFailure)
        assertEquals(Phase.Preparing, coordinator.phase)
    }

    @Test fun badProxyLeavesInstalledRustTierAndItsIntent() {
        val coordinator = HostedModeCoordinator()
        val rt = coordinator.requestRustTier(id)
        assertTrue(coordinator.installed(rt, rt.desired))
        val proxy = coordinator.requestProxy(true)
        coordinator.reject(proxy, Failure(Channel.Proxy, "invalid_profile"))
        assertEquals(Mode(rustTier = id), coordinator.actual)
        assertEquals(Mode(rustTier = id), coordinator.request.desired)
        assertEquals("invalid_profile", coordinator.proxyFailure)
        assertNull(coordinator.rustTierFailure)
    }

    @Test fun deniedRustTierLeavesProxyAndCanRetry() {
        val coordinator = HostedModeCoordinator()
        val proxy = coordinator.requestProxy(true)
        assertTrue(coordinator.installed(proxy, proxy.desired))
        val rt = coordinator.requestRustTier(id)
        coordinator.reject(rt, Failure(Channel.RustTier, "controller_denied"), rollbackDesired = false)
        assertEquals(Mode(true), coordinator.actual)
        assertEquals(Mode(true, id), coordinator.request.desired)
        assertNotEquals(rt.generation, coordinator.requestRustTier(id).generation)
        assertNull(coordinator.rustTierFailure)
    }

    @Test fun lateInstallAndCompensationCannotPublishAcrossIntentOrRevoke() {
        val coordinator = HostedModeCoordinator()
        val first = coordinator.requestProxy(true)
        assertTrue(coordinator.installed(first, first.desired))
        val recovery = coordinator.requestRustTier(id)
        val latest = coordinator.requestRustTier(null)
        assertFalse(coordinator.installed(recovery, recovery.desired))
        assertEquals(first.generation, coordinator.installationGeneration)
        coordinator.revoke()
        assertFalse(coordinator.installed(latest, latest.desired))
        assertNull(coordinator.installationGeneration)
        assertEquals(Mode(), coordinator.actual)
    }

    @Test fun failedRetirementExposesSystemIssueWithNoEnabledIntent() {
        val coordinator = HostedModeCoordinator()
        val on = coordinator.requestProxy(true)
        assertTrue(coordinator.installed(on, on.desired))
        val off = coordinator.requestProxy(false)
        coordinator.retirementUnconfirmed()
        assertFalse(coordinator.installed(on, on.desired))
        assertFalse(coordinator.installed(off, Mode(true)))
        assertEquals(Mode(), coordinator.actual)
        assertEquals(Phase.Unknown, coordinator.phase)
        assertEquals("retirement_unconfirmed", coordinator.systemFailure)
    }

    @Test fun aFailureCompletingDuringRevocationCannotBecomeAStartupRejection() {
        val coordinator = HostedModeCoordinator()
        val first = coordinator.requestProxy(true)
        assertTrue(coordinator.installed(first, first.desired))
        coordinator.revoke()
        coordinator.reject(coordinator.request, Failure(Channel.System, "android_vpn_permission"))
        assertEquals(Phase.Revoked, coordinator.phase)
        assertEquals(Mode(), coordinator.actual)
        assertNull(coordinator.installationGeneration)
    }

    @Test fun lateCleanupFailureCannotReplaceTheUnconfirmedRetirementReceipt() {
        val coordinator = HostedModeCoordinator()
        val first = coordinator.requestProxy(true)
        assertTrue(coordinator.installed(first, first.desired))
        val next = coordinator.requestProxy(false)
        coordinator.retirementUnconfirmed()
        coordinator.reject(next, Failure(Channel.Proxy, "cleanup_failed"))
        assertEquals(Phase.Unknown, coordinator.phase)
        assertEquals("retirement_unconfirmed", coordinator.systemFailure)
        assertFalse(coordinator.installed(next, Mode(true)))
    }

    @Test fun revocationFencesQueuedWorkBeforeNativeRetirement() {
        val coordinator = HostedModeCoordinator()
        val queued = coordinator.requestProxy(true)
        coordinator.revoke()
        coordinator.phase(queued, Phase.HandingOff)
        assertFalse(coordinator.current(queued))
        assertEquals(Phase.Revoked, coordinator.phase)
        assertEquals(Mode(), coordinator.request.desired)
    }

    @Test
    fun platformsWithoutPrefixExclusionDoNotEnterHostedRouteConfiguration() {
        for (sdk in listOf(24, 28, 29, 32)) assertFalse(supportsHostedRoutes(sdk))
        for (sdk in listOf(33, 36)) assertTrue(supportsHostedRoutes(sdk))
    }

    @Test
    fun nonRecoveryInstallClearsMatchingChannelFailuresWhileRecoveryPreservesThem() {
        val coordinator = HostedModeCoordinator()
        val proxy = coordinator.requestProxy(true)
        coordinator.reject(proxy, Failure(Channel.System, "route_install_failed"), rollbackDesired = false)
        assertEquals("route_install_failed", coordinator.proxyFailure)
        assertEquals("route_install_failed", coordinator.systemFailure)

        assertTrue(coordinator.installed(proxy, proxy.desired, recovery = false))
        assertNull(coordinator.proxyFailure)
        assertNull(coordinator.systemFailure)

        val rt = coordinator.requestRustTier(id)
        coordinator.reject(rt, Failure(Channel.RustTier, "route_install_failed"), rollbackDesired = false)
        assertEquals("route_install_failed", coordinator.rustTierFailure)
        assertTrue(coordinator.installed(rt, Mode(proxy = true), recovery = true))
        assertEquals("route_install_failed", coordinator.rustTierFailure)

        assertTrue(coordinator.installed(rt, rt.desired, recovery = false))
        assertNull(coordinator.rustTierFailure)
    }

    @Test fun closeEitherSideWhenTheSoleRemainingUidDisappears() {
        for (closeProxy in listOf(true, false)) {
            val modes = HostedModeCoordinator()
            modes.requestProxy(true)
            val both = modes.requestRustTier(id)
            assertTrue(modes.installed(both, both.desired))
            val close = if (closeProxy) modes.requestProxy(false) else modes.requestRustTier(null)
            val allow = VpnAppCapture("allow", setOf("qa.a"))
            fun inventory(uid: Int?) = hostedInventoryCapture(
                allow.takeUnless { closeProxy }, allow.takeIf { closeProxy },
                HostedAppInventory({ uid?.let { HostedPackageIdentity(it, null) } }, { setOf("qa.a") }),
            )
            val retained = if (closeProxy) Channel.RustTier else Channel.Proxy
            assertNull(inventory(123).emptyScope())
            assertNull(inventory(124).emptyScope())
            val failure = requireNotNull(inventory(null).emptyScope())
            assertEquals(retained, failure.channel)
            assertTrue(modes.mustWithdrawBoth(close, failure.channel))
            assertFalse(modes.mustWithdrawBoth(close, if (closeProxy) Channel.Proxy else Channel.RustTier))
            assertTrue(modes.installed(close, Mode()))
            modes.reject(close, failure)
            assertEquals(Mode(), modes.actual)
            assertEquals(Mode(), modes.request.desired)
            assertEquals(failure.code, if (closeProxy) modes.rustTierFailure else modes.proxyFailure)
            assertFalse(modes.mustWithdrawBoth(close, retained))
        }
    }

    @Test fun onlyTheCurrentLiveInstallationCanAcknowledgeAForwardingChange() {
        val modes = HostedModeCoordinator()
        val on = modes.requestProxy(true)
        fun result(request: HostedModeCoordinator.Request, reader: Mode = modes.actual, granted: Boolean = true) =
            modes.outcome(request, reader, granted)
        assertEquals(HostedModeCoordinator.Outcome.Waiting, result(on))
        assertTrue(modes.installed(on, on.desired))
        modes.phase(on, Phase.Applied)
        assertEquals(HostedModeCoordinator.Outcome.Applied, result(on))
        assertEquals(HostedModeCoordinator.Outcome.Failed, result(on, Mode()))
        assertEquals(HostedModeCoordinator.Outcome.Revoked, result(on, granted = false))
        val again = modes.requestProxy(true)
        modes.phase(again, Phase.Applied)
        assertEquals(HostedModeCoordinator.Outcome.Failed, result(again))
        val sequence = modes.installationSequence
        modes.confirmExisting(again, modes.actual)
        assertEquals(sequence, modes.installationSequence)
        assertEquals(HostedModeCoordinator.Outcome.Applied, result(again))
        val pending = modes.requestRustTier(id)
        modes.phase(pending, Phase.AwaitingSignature)
        assertEquals(HostedModeCoordinator.Outcome.Waiting, result(pending))
        modes.requestProxy(false)
        assertEquals(HostedModeCoordinator.Outcome.Superseded, result(pending))
        modes.revoke()
        assertEquals(HostedModeCoordinator.Outcome.Revoked, result(pending))
    }
}
