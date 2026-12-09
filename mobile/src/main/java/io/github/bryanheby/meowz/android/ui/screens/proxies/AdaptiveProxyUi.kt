package io.github.bryanheby.meowz.android.ui.screens.proxies

import io.github.bryanheby.meowz.android.api.AdaptiveMember
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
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
    data class Complete(val result: AdaptiveSpeedResult) : AdaptiveProbeState
    data object Failed : AdaptiveProbeState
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
            if (e is MeowzAndroidApiException.Http && e.code == 409) AdaptiveProbeState.Busy
            else AdaptiveProbeState.Failed
        }
        if (!isCurrent()) return false
        publish(step, state)
        // Stop on contention rather than flooding the core with rejected calls.
        if (state == AdaptiveProbeState.Busy) return false
    }
    return true
}
