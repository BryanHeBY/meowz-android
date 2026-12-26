package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Binder loss and a queued stop carry no evidence that the previous reader retired. */
internal fun HostedVpnModeState?.confirmsRustTierExit(previousGeneration: Long): Boolean =
    this != null && generation > previousGeneration && hasExitedRustTier()

private fun HostedVpnModeState.hasExitedRustTier(): Boolean =
    !actualRustTier && !desiredRustTier && recoveringRustTierNetwork == null &&
        phase == "Applied" && systemFailure == null && rustTierFailure == null

private enum class SwitchStep { Wait, Leave, Ready, Refused }

/**
 * A bound Stopped snapshot is the normal cold-start state. It is also the final
 * acknowledgement for an RT-only stop, whose short Applied frame can be conflated
 * with Stopping and Revoked. A surviving proxy must confirm the exit in the same run.
 */
internal suspend fun awaitRustTierSwitch(
    lifecycle: StateFlow<VpnLifecycle>,
    hosted: StateFlow<HostedVpnModeState?>,
    sameTarget: () -> Boolean,
    leave: () -> Boolean,
): Boolean = withTimeoutOrNull(5_000L) {
    val initial = lifecycle.first { it.binding > 0 && it.state != ServiceState.Idle }
    var leaving: Long? = null
    fun step(): SwitchStep {
        val session = lifecycle.value
        val mode = hosted.value
        if (session.binding != initial.binding) return SwitchStep.Refused
        if (session.state == ServiceState.Stopped && session.runId == null) {
            return if (mode == null || (!mode.actualRustTier && !mode.desiredRustTier &&
                    mode.recoveringRustTierNetwork == null)
            ) SwitchStep.Ready else SwitchStep.Refused
        }
        if (session.runId == null || session.runId != initial.runId) return SwitchStep.Refused
        if (session.state != ServiceState.Connected || mode == null) return SwitchStep.Wait
        val previous = leaving
        if (previous != null) {
            if (mode.generation <= previous) return SwitchStep.Wait
            if (mode.desiredRustTier || mode.phase == "Rejected") return SwitchStep.Refused
            return if (mode.actualProxy && mode.confirmsRustTierExit(previous)) SwitchStep.Ready else SwitchStep.Wait
        }
        // HandingOff and Unknown deliberately report no live readers. Neither
        // permits a second command to replace the in-flight retirement.
        return when (mode.phase) {
            "Applied" -> when {
                mode.hasExitedRustTier() -> SwitchStep.Ready
                mode.actualRustTier && mode.desiredRustTier && sameTarget() -> SwitchStep.Ready
                else -> SwitchStep.Leave
            }
            "AwaitingSignature", "AwaitingReview", "Rejected" -> SwitchStep.Leave
            else -> SwitchStep.Wait
        }
    }

    // Re-read both flows on wake-up. Never act on a queued pair of stale values.
    val updates = combine(lifecycle, hosted) { _, _ -> step() }
    val first = updates.first { it != SwitchStep.Wait }
    if (first == SwitchStep.Leave) {
        val before = hosted.value ?: return@withTimeoutOrNull false
        if (step() != SwitchStep.Leave || hosted.value != before) return@withTimeoutOrNull false
        leaving = before.generation
        currentCoroutineContext().ensureActive()
        if (!leave()) return@withTimeoutOrNull false
        if (updates.first { it != SwitchStep.Wait } != SwitchStep.Ready) return@withTimeoutOrNull false
    } else if (first != SwitchStep.Ready) {
        return@withTimeoutOrNull false
    }
    currentCoroutineContext().ensureActive()
    step() == SwitchStep.Ready
} ?: false
