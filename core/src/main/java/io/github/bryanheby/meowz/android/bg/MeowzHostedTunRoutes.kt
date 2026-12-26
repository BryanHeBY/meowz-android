package io.github.bryanheby.meowz.android.bg

import android.net.InetAddresses
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.RouteInfo
import android.net.VpnService
import android.system.OsConstants
import androidx.annotation.RequiresApi
import org.rusttier.android.HostedPhysicalLan
import org.rusttier.android.HostedPrefix
import org.rusttier.android.HostedRouteOffer

internal data class VpnChannelSelection(val proxy: Boolean, val rustTier: Boolean) {
    fun withProxy(enabled: Boolean) = copy(proxy = enabled)
    fun withRustTier(enabled: Boolean) = copy(rustTier = enabled)
    val needsTun get() = proxy || rustTier
}

internal data class VpnTransportAddresses(
    val ipv4Cidr: String,
    val ipv4Dns: String,
    val ipv6Cidr: String?,
)

internal class HostedRouteConflict(val code: String) : IllegalArgumentException(code)

/** Only the proxy channel installs default routes and its DNS stub. */
@RequiresApi(33)
internal object MeowzHostedTunRoutes {
    fun physicalLan(physical: LinkProperties): HostedPhysicalLan = HostedPhysicalLan(
        physical.routes.filter {
            it.type == RouteInfo.RTN_UNICAST && it.`interface` == physical.interfaceName &&
                it.destination.prefixLength > 0 && !it.hasGateway()
        }.mapTo(linkedSetOf()) {
            checkNotNull(HostedPrefix.fromAddress(it.destination.address.address, it.destination.prefixLength))
        },
        physical.linkAddresses.mapNotNullTo(linkedSetOf()) {
            HostedPrefix.fromAddress(it.address.address, it.prefixLength)
        },
    )

    fun configure(
        builder: VpnService.Builder,
        mode: VpnChannelSelection,
        transport: VpnTransportAddresses,
        lan: HostedPhysicalLan,
        offer: HostedRouteOffer?,
    ) {
        require(mode.needsTun && mode.rustTier == (offer != null))
        val localTransport = listOfNotNull(transport.ipv4Cidr, transport.ipv6Cidr)
            .map { checkNotNull(HostedPrefix.parse(it)) }
        // The offer was already checked by MeowzHostedRouteReview against the signed network.
        val effective = offer?.let {
            it.plan.forPhysicalLan(lan) ?: throw HostedRouteConflict("rusttier_address_lan_conflict")
        }
        if (localTransport.any { local -> lan.addresses.any { it.address() == local.address() } || lan.routes.any(local::overlaps) }) {
            throw HostedRouteConflict("physical_lan_conflict")
        }
        val assigned = effective?.addresses.orEmpty()
        if ((offer?.plan?.routes.orEmpty() + assigned).any { route ->
            localTransport.any(route::overlaps)
        }) throw HostedRouteConflict("transport_overlap")

        (localTransport + assigned).distinct().forEach {
            builder.addAddress(it.address(), it.length)
        }
        effective?.routes?.forEach { builder.addRoute(IpPrefix(it.address(), it.length)) }
        if (mode.proxy) {
            builder.addDnsServer(InetAddresses.parseNumericAddress(transport.ipv4Dns))
            builder.addRoute("0.0.0.0", 0)
            if (transport.ipv6Cidr != null) builder.addRoute("::", 0)
        } else {
            // No IPv6 RT scope is admitted here. Unclaimed IPv6 remains on
            // the physical network, with no proxy or RT default route.
            builder.allowFamily(OsConstants.AF_INET6)
        }
        // Android can add a connected route for an installed address.
        (lan.routes + effective?.additionalLocalExclusions.orEmpty()).forEach {
            builder.excludeRoute(IpPrefix(it.address(), it.length))
        }
    }
}
