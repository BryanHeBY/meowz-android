package io.github.bryanheby.meowz.android.bg

import org.rusttier.android.HostedPrefix
import org.rusttier.android.HostedRouteAdmission
import org.rusttier.android.HostedRoutePlan

/** Evidence needed for the new descriptor of an Android VPN handoff. */
internal class HostedTunInstallationExpectation(
    private val effectivePlan: HostedRoutePlan,
    private val transport: HostedPrefix,
    private val withProxy: Boolean,
    private val replacedInterface: String?,
    private val physicalLan: Set<HostedPrefix> = emptySet(),
) {
    fun matches(
        interfaceName: String,
        mtu: Int,
        addresses: Set<HostedPrefix>,
        routes: Set<HostedPrefix>,
        excluded: Set<HostedPrefix> = emptySet(),
    ): Boolean =
        interfaceName != replacedInterface && mtu == effectivePlan.mtu && transport in addresses &&
            addresses.containsAll(effectivePlan.addresses) &&
            HostedRouteAdmission.routesMatch(effectivePlan, physicalLan, routes, excluded) &&
            (ipv4Default in routes) == withProxy

    private companion object {
        val ipv4Default = checkNotNull(HostedPrefix.parse("0.0.0.0/0"))
    }
}
