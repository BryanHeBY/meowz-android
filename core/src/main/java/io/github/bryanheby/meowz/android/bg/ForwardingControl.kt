package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Shared Binder result and applied state; master VPN status is independent. */
object ForwardingControl {
    const val APPLIED = 0
    const val FAILED = -1
    const val OFFLINE = 2
    const val REBUILT = 3
    const val STOPPED = 4
    const val INDETERMINATE = 5

    internal const val PROXY = 1
    // Stable provider-neutral Binder wire bit. Legacy methods keep their name.
    internal const val OVERLAY = OverlayBackendSelection.OVERLAY_FORWARDING
    internal const val ZEROTIER = OVERLAY
}

/** Fields set in Builder and allowed to vary without restarting the meowz engine.
 * The addresses, family routes, DNS stub and MTU are otherwise fixed by VpnService.
 */
internal data class TunEnvelope(
    val capture: VpnAppCapture,
    val ipv6: Boolean,
    val metered: Boolean,
    val addresses: TunAddressPlan = TunAddressPlan.DEFAULT,
) {
    fun requiresNewInterface(other: TunEnvelope): Boolean =
        ipv6 != other.ipv6 || metered != other.metered || addresses != other.addresses ||
            capture.canonical() != other.capture.canonical()

    /** No native option for legacy defaults, to keep older SDKs compatible. */
    fun addressConfig(): JsonObject? = if (addresses == TunAddressPlan.DEFAULT) null else buildJsonObject {
        put("version", 1)
        put("ipv4_address", addresses.ipv4Address)
        put("ipv4_prefix", addresses.ipv4Prefix)
        put("ipv4_dns", addresses.ipv4Dns)
        if (ipv6) {
            put("ipv6_address", addresses.ipv6Address)
            put("ipv6_prefix", addresses.ipv6Prefix)
        }
    }
}

/** Snapshot from the started profile, shared by native start and ZeroTier's
 * live updates. DNS changes do not replace the Android interface in-place. */
internal data class TunPlan(
    val envelope: TunEnvelope,
    val overlayEnabled: Boolean,
    val overlayJson: String,
    val dnsHijacking: Boolean,
    val rustTierPrivate: RustTierColdStart.Prepared? = null,
) {
    fun nativeConfig(proxyForwarding: Boolean, hostedMtu: Int? = null): String {
        val overlay = Json.parseToJsonElement(overlayJson).jsonObject
        return JsonObject(overlay.toMutableMap().apply {
            put("proxy_forwarding", JsonPrimitive(proxyForwarding))
            put("dns_hijacking", JsonPrimitive(dnsHijacking))
            // Only the installed hosted route offer can select the packet attachment MTU.
            remove("hosted_packet_mtu")
            hostedMtu?.let { put("hosted_packet_mtu", JsonPrimitive(it)) }
            rustTierPrivate?.let {
                put("overlay_backend", JsonPrimitive("rusttier-one"))
                put("rusttier_private_plan", Json.parseToJsonElement(it.registrationPlan()))
            }
            // The service plan, not any provider configuration, owns these addresses.
            remove("tun_address_plan")
            envelope.addressConfig()?.let { put("tun_address_plan", it) }
        }).toString()
    }
}

/** Active sessions retain their established address even if the preference changes. */
internal fun selectTunAddresses(
    established: TunAddressPlan?,
    saved: () -> TunAddressPlan,
    nativeSupported: () -> Boolean,
): TunAddressPlan = established ?: saved().let {
    if (it == TunAddressPlan.DEFAULT || nativeSupported()) it else TunAddressPlan.DEFAULT
}

private fun VpnAppCapture.canonical(): VpnAppCapture =
    if (mode == "all" || (mode == "exclude" && packages.isEmpty())) VpnAppCapture("all") else this

/** IPv4 DNS always enters the TUN. With no IPv6 address, route, DNS server,
 * or allowFamily call, Android blocks IPv6 for the apps covered by the VPN.
 */
internal fun configureVpnIp(
    ipv6: Boolean,
    addAddress: (String, Int) -> Unit,
    addRoute: (String, Int) -> Unit,
    addDnsServer: (String) -> Unit,
    addresses: TunAddressPlan = TunAddressPlan.DEFAULT,
) {
    addAddress(addresses.ipv4Address, addresses.ipv4Prefix)
    addDnsServer(addresses.ipv4Dns)
    addRoute("0.0.0.0", 0)
    if (ipv6) {
        addAddress(addresses.ipv6Address, addresses.ipv6Prefix)
        addRoute("::", 0)
    }
}
