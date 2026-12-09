package io.github.bryanheby.meowz.android.api

import kotlinx.serialization.Serializable

@Serializable
data class AdaptiveGroupStatus(val members: List<AdaptiveMember>)

@Serializable
data class AdaptiveMember(
    val name: String,
    val share: Double? = null,
    val udpShare: Double? = null,
    val available: Boolean? = null,
    val udpAvailable: Boolean? = null,
) {
    val tcpFraction: Float? get() = share.normalizedFraction()
    val udpFraction: Float? get() = udpShare.normalizedFraction()
}

private fun Double?.normalizedFraction(): Float? =
    this?.takeIf { it.isFinite() && it in 0.0..1.0 }?.toFloat()

@Serializable
data class AdaptiveSpeedResult(val mbps: Double, val applied: Boolean, val bytes: Long = 0)
