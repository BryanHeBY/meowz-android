package io.github.bryanheby.meowz.android.aidl

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** The state and engine identity captured together by the VPN service. */
@Parcelize
data class VpnServiceSnapshot(
    val state: Int,
    val revision: Long = 0,
    val runId: String? = null,
    val profileId: Long? = null,
    val profileName: String = "",
    val controller: ControllerEndpoint? = null,
    val tunAddresses: VpnTunAddresses? = null,
    val hostedMode: HostedVpnModeState? = null,
    val mixedListener: io.github.bryanheby.meowz.android.contract.MixedListenerStatus? = null,
) : Parcelable

/** Coordinator intent and installation from the same private service process. */
@Parcelize
data class HostedVpnModeState(
    val generation: Long,
    val desiredProxy: Boolean,
    val desiredRustTier: Boolean,
    val actualProxy: Boolean,
    val actualRustTier: Boolean,
    val phase: String,
    val proxyFailure: String?,
    val rustTierFailure: String?,
    val installGeneration: Long? = null,
    val systemFailure: String? = null,
    val installationSequence: Long? = null,
    val installationCameFromRecovery: Boolean = false,
    val reviewId: String? = null,
    val reviewFailure: String? = null,
    val proxyAppPolicy: String? = null,
    val rustTierAppPolicy: String? = null,
    val recoveringRustTierNetwork: String? = null,
    val recoveringProxy: Boolean = false,
) : Parcelable

/** Local interface addresses, published only after the native attachment accepts the same plan. */
@Parcelize
data class VpnTunAddresses(val ipv4Cidr: String, val ipv6Cidr: String?) : Parcelable

/** The app controller address and capability for exactly one engine run. */
@Parcelize
data class ControllerEndpoint(val port: Int, private val capability: String) : Parcelable {
    init {
        require(port in 1..65535 && capability.length == 64 && capability.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Invalid app controller endpoint"
        }
    }

    fun authorizationHeader(): String = "Bearer $capability"

    override fun toString(): String = "ControllerEndpoint(port=$port)"
}
