package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostedLanRefreshTest {
    @Test
    fun debouncesBurstUntilSettleDelayAndCancelsIfSuperseded() = runTest {
        var calls = 0
        val coordinator = HostedLanRefreshCoordinator(settleDelayMs = 250L, retryBaseDelayMs = 300L, maxAttempts = 3)
        val pending = async {
            coordinator.run(isCurrent = { true }) {
                calls++
                HostedLanRefreshOutcome.Applied
            }
        }
        runCurrent()
        assertEquals(0, calls)
        advanceTimeBy(249L)
        runCurrent()
        assertEquals(0, calls)
        advanceTimeBy(1L)
        assertEquals(HostedLanRefreshOutcome.Applied, pending.await())
        assertEquals(1, calls)

        var current = true
        var supersededCalls = 0
        val cancelled = async {
            coordinator.run(isCurrent = { current }) {
                supersededCalls++
                HostedLanRefreshOutcome.Applied
            }
        }
        runCurrent()
        advanceTimeBy(100L)
        current = false
        advanceTimeBy(200L)
        assertEquals(HostedLanRefreshOutcome.Superseded, cancelled.await())
        assertEquals(0, supersededCalls)
    }

    @Test
    fun retriesTransientFailuresWithExponentialBackoffAndMarksFinalAttempt() = runTest {
        val timestamps = mutableListOf<Long>()
        val finals = mutableListOf<Boolean>()
        val coordinator = HostedLanRefreshCoordinator(settleDelayMs = 250L, retryBaseDelayMs = 300L, maxAttempts = 3)
        val result = coordinator.run(isCurrent = { true }) { isFinal ->
            timestamps += testScheduler.currentTime
            finals += isFinal
            HostedLanRefreshOutcome.RetryableFailed
        }
        assertEquals(HostedLanRefreshOutcome.RetryableFailed, result)
        assertEquals(listOf(250L, 550L, 1150L), timestamps)
        assertEquals(listOf(false, false, true), finals)
    }

    @Test
    fun stopsRetryingOnceRecoveredOnSecondAttempt() = runTest {
        var attempts = 0
        val coordinator = HostedLanRefreshCoordinator(settleDelayMs = 100L, retryBaseDelayMs = 300L, maxAttempts = 3)
        val result = coordinator.run(isCurrent = { true }) { isFinal ->
            assertFalse(isFinal)
            if (++attempts == 1) HostedLanRefreshOutcome.RetryableFailed else HostedLanRefreshOutcome.Applied
        }
        assertEquals(HostedLanRefreshOutcome.Applied, result)
        assertEquals(2, attempts)
    }

    @Test
    fun terminalFailuresDoNotRetry() = runTest {
        for (terminal in listOf(
            HostedLanRefreshOutcome.TerminalFailed,
            HostedLanRefreshOutcome.Superseded,
            HostedLanRefreshOutcome.Applied,
        )) {
            var attempts = 0
            val coordinator = HostedLanRefreshCoordinator(settleDelayMs = 0L, retryBaseDelayMs = 300L, maxAttempts = 3)
            assertEquals(terminal, coordinator.run(isCurrent = { true }) {
                attempts++
                terminal
            })
            assertEquals(1, attempts)
        }
    }

    @Test
    fun retryableFailureClassificationChecksPermissionState() {
        assertTrue(isRetryableHostedLanFailure("route_install_failed", permissionGranted = false))
        assertTrue(isRetryableHostedLanFailure("recovery_failed", permissionGranted = true))
        assertTrue(isRetryableHostedLanFailure("android_vpn_permission", permissionGranted = true))
        assertFalse(isRetryableHostedLanFailure("android_vpn_permission", permissionGranted = false))
        assertFalse(isRetryableHostedLanFailure("physical_lan_conflict", permissionGranted = true))
        assertFalse(isRetryableHostedLanFailure("rusttier_address_lan_conflict", permissionGranted = true))
        assertFalse(isRetryableHostedLanFailure("retirement_unconfirmed", permissionGranted = true))
        assertFalse(isRetryableHostedLanFailure("superseded", permissionGranted = true))
        assertFalse(isRetryableHostedLanFailure("vpn_proxy_app_rules_empty", permissionGranted = true))
        assertFalse(isRetryableHostedLanFailure("vpn_app_capture_unavailable", permissionGranted = true))
    }

    @Test
    fun preflightFailureClassificationAssignsProxyOnlyConflictsToProxyChannel() {
        assertEquals(
            HostedModeCoordinator.Failure(HostedModeCoordinator.Channel.Proxy, "physical_lan_conflict"),
            classifyHostedPreflightFailure(
                conflictCode = "physical_lan_conflict",
                hasRustTierRoute = false,
                hasApprovedOffer = false,
                proxyChanging = false,
            ),
        )
        assertEquals(
            HostedModeCoordinator.Failure(HostedModeCoordinator.Channel.Proxy, "tun_preflight_failed"),
            classifyHostedPreflightFailure(
                conflictCode = null,
                hasRustTierRoute = false,
                hasApprovedOffer = false,
                proxyChanging = false,
            ),
        )
        assertEquals(
            HostedModeCoordinator.Failure(HostedModeCoordinator.Channel.RustTier, "rusttier_address_lan_conflict"),
            classifyHostedPreflightFailure(
                conflictCode = "rusttier_address_lan_conflict",
                hasRustTierRoute = true,
                hasApprovedOffer = true,
                proxyChanging = true,
            ),
        )
        assertEquals(
            HostedModeCoordinator.Failure(HostedModeCoordinator.Channel.RustTier, "physical_lan_conflict"),
            classifyHostedPreflightFailure(
                conflictCode = "physical_lan_conflict",
                hasRustTierRoute = true,
                hasApprovedOffer = true,
                proxyChanging = false,
            ),
        )
        assertEquals(
            HostedModeCoordinator.Failure(HostedModeCoordinator.Channel.Proxy, "physical_lan_conflict"),
            classifyHostedPreflightFailure(
                conflictCode = "physical_lan_conflict",
                hasRustTierRoute = true,
                hasApprovedOffer = false,
                proxyChanging = true,
            ),
        )
    }
}
