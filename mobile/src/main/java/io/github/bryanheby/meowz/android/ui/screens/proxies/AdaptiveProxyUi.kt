package io.github.bryanheby.meowz.android.ui.screens.proxies

import io.github.bryanheby.meowz.android.api.AdaptiveMember
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedFailure
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
import io.github.bryanheby.meowz.android.api.adaptiveSpeedFailure
import io.github.bryanheby.meowz.android.api.BOUNDED_SPEED_MAX_STEPS
import io.github.bryanheby.meowz.android.api.BOUNDED_SPEED_TOTAL_MS
import io.github.bryanheby.meowz.android.api.BoundedAdaptiveSpeedReceipt
import kotlinx.coroutines.withTimeoutOrNull
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException

internal enum class AdaptiveShareSort { Source, Tcp, Udp }

internal sealed interface SchedulingShare {
    data object Unknown : SchedulingShare
    data object Unsupported : SchedulingShare
    data class Unavailable(val confirmedZero: Boolean) : SchedulingShare
    data class Reported(val fraction: Float) : SchedulingShare
}

internal data class AdaptiveShares(val tcp: SchedulingShare, val udp: SchedulingShare) {
    val score: Float?
        get() {
            val tcpValue = tcp.contribution() ?: return null
            val udpValue = udp.contribution() ?: return null
            return 0.9f * tcpValue + 0.1f * udpValue
        }
}

private fun SchedulingShare.contribution(): Float? = when (this) {
    is SchedulingShare.Reported -> fraction
    SchedulingShare.Unsupported -> 0f
    is SchedulingShare.Unavailable -> if (confirmedZero) 0f else null
    SchedulingShare.Unknown -> null
}

internal fun adaptiveShares(member: AdaptiveMember?, udpSupported: Boolean?): AdaptiveShares = AdaptiveShares(
    tcp = schedulingShare(member?.tcpFraction, member?.available),
    udp = if (udpSupported == false) SchedulingShare.Unsupported else
        schedulingShare(member?.udpFraction, member?.udpAvailable),
)

private fun schedulingShare(fraction: Float?, available: Boolean?): SchedulingShare = when {
    available == false -> SchedulingShare.Unavailable(confirmedZero = fraction == 0f)
    available == true && fraction != null -> SchedulingShare.Reported(fraction)
    else -> SchedulingShare.Unknown
}

/** Only the unfiltered controller snapshot establishes the per-group color scale. */
internal fun adaptiveGroupTint(members: List<AdaptiveMember>): Map<String, Float> =
    groupTint(members.associate { it.name to adaptiveShares(it, udpSupported = null) })

internal fun groupTint(shares: Map<String, AdaptiveShares>): Map<String, Float> {
    val scores = shares.mapNotNull { (name, value) -> value.score?.let { name to it } }.toMap()
    val maximum = scores.values.maxOrNull()?.takeIf { it > 0f } ?: return scores
    return scores.mapValues { (_, score) -> score / maximum }
}

internal fun List<ProxyNodeUi>.orderedByShare(
    sort: AdaptiveShareSort,
    shares: Map<String, AdaptiveShares>,
): List<ProxyNodeUi> = when (sort) {
    AdaptiveShareSort.Source -> this
    else -> sortedByDescending { node ->
        val share = shares[node.name]?.let { if (sort == AdaptiveShareSort.Tcp) it.tcp else it.udp }
        (share as? SchedulingShare.Reported)?.fraction ?: -1f
    }
}

/** The picker only exposes this preset. The controller enforces the byte/time ceilings. */
enum class AdaptiveProbeDirection(val url: String) {
    Download("https://speed.cloudflare.com/__down?bytes=1048576"),
    Upload("https://speed.cloudflare.com/__up"),
}

data class AdaptiveProbeStep(val member: String, val direction: AdaptiveProbeDirection)

sealed interface AdaptiveProbeState {
    data object Waiting : AdaptiveProbeState
    data object Running : AdaptiveProbeState
    data class Complete(val result: AdaptiveSpeedResult, val httpStatus: Int? = null) : AdaptiveProbeState
    data class Incomplete(val bytes: Long, val httpStatus: Int) : AdaptiveProbeState
    data object OverBudget : AdaptiveProbeState
    data object Unconfirmed : AdaptiveProbeState
    data class Failed(val reason: AdaptiveSpeedFailure) : AdaptiveProbeState
    data object Busy : AdaptiveProbeState
    data object Cancelled : AdaptiveProbeState
    data object Skipped : AdaptiveProbeState
}

internal fun adaptiveProbePlan(
    members: List<String>,
    download: Boolean,
    upload: Boolean,
): List<AdaptiveProbeStep> = members.distinct().flatMap { name ->
    buildList {
        if (download) add(AdaptiveProbeStep(name, AdaptiveProbeDirection.Download))
        if (upload) add(AdaptiveProbeStep(name, AdaptiveProbeDirection.Upload))
    }
}

internal fun Map<AdaptiveProbeStep, AdaptiveProbeState>.finishPending(
    state: AdaptiveProbeState,
): Map<AdaptiveProbeStep, AdaptiveProbeState> = mapValues { (_, value) ->
    if (value == AdaptiveProbeState.Running || value == AdaptiveProbeState.Waiting) state else value
}

internal suspend fun runBoundedAdaptiveProbePlan(
    plan: List<AdaptiveProbeStep>,
    isCurrent: () -> Boolean,
    publish: (AdaptiveProbeStep, AdaptiveProbeState) -> Unit,
    measure: suspend (AdaptiveProbeStep, Int) -> BoundedAdaptiveSpeedReceipt,
) {
    if (!isCurrent()) return
    if (plan.size > BOUNDED_SPEED_MAX_STEPS) {
        plan.forEach { publish(it, AdaptiveProbeState.OverBudget) }
        return
    }
    var active: AdaptiveProbeStep? = null
    val terminal = withTimeoutOrNull(BOUNDED_SPEED_TOTAL_MS) {
        for ((index, step) in plan.withIndex()) {
            if (!isCurrent()) return@withTimeoutOrNull Unit
            active = step
            publish(step, AdaptiveProbeState.Running)
            val state = try {
                val receipt = measure(step, index)
                if (receipt.bodyOutcome == "complete") {
                    AdaptiveProbeState.Complete(receipt.asCompleteResult(), receipt.httpStatus)
                } else {
                    AdaptiveProbeState.Incomplete(receipt.bytes, receipt.httpStatus)
                }
            } catch (exception: MeowzAndroidApiException) {
                when {
                    exception is MeowzAndroidApiException.Decode ||
                        (exception is MeowzAndroidApiException.Http && exception.code in setOf(404, 405, 501)) ->
                        AdaptiveProbeState.Unconfirmed
                    else -> exception.toProbeFailure()
                }
            }
            if (!isCurrent()) return@withTimeoutOrNull Unit
            publish(step, state)
            active = null
            if (state !is AdaptiveProbeState.Complete) {
                plan.drop(index + 1).forEach { publish(it, AdaptiveProbeState.Skipped) }
                break
            }
        }
    }
    if (terminal == null && isCurrent()) {
        val running = active
        if (running != null) {
            publish(running, AdaptiveProbeState.Failed(AdaptiveSpeedFailure.ControllerTimeout))
            plan.drop(plan.indexOf(running) + 1).forEach { publish(it, AdaptiveProbeState.Skipped) }
        }
    }
}

private fun MeowzAndroidApiException.toProbeFailure(): AdaptiveProbeState =
    when (val reason = adaptiveSpeedFailure()) {
        AdaptiveSpeedFailure.Busy -> AdaptiveProbeState.Busy
        AdaptiveSpeedFailure.Cancelled -> AdaptiveProbeState.Cancelled
        else -> AdaptiveProbeState.Failed(reason)
    }

internal suspend fun runAdaptiveProbePlan(
    plan: List<AdaptiveProbeStep>,
    isCurrent: () -> Boolean,
    publish: (AdaptiveProbeStep, AdaptiveProbeState) -> Unit,
    measure: suspend (AdaptiveProbeStep) -> AdaptiveSpeedResult,
): Boolean {
    for (step in plan) {
        if (!isCurrent()) return false
        publish(step, AdaptiveProbeState.Running)
        val state = try {
            AdaptiveProbeState.Complete(measure(step))
        } catch (e: MeowzAndroidApiException) {
            e.toProbeFailure()
        }
        if (!isCurrent()) return false
        publish(step, state)
        // Stop on contention or cancellation rather than flooding the core with rejected calls.
        if (state == AdaptiveProbeState.Busy || state == AdaptiveProbeState.Cancelled) return false
    }
    return true
}
