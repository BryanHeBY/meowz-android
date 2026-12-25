package io.github.bryanheby.meowz.android.preference

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Only non-VPN links, not the current TUN or an internet default route. */
@Suppress("DEPRECATION")
fun Context.activePhysicalTunCidrs(): List<String> {
    val connectivity = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
    return connectivity.allNetworks.flatMap { network ->
        if (connectivity.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true
        ) {
            emptyList()
        } else {
            val link = connectivity.getLinkProperties(network) ?: return@flatMap emptyList()
            link.linkAddresses.mapNotNull { address ->
                address.address.takeUnless { it.isLinkLocalAddress }?.hostAddress?.let {
                    it.substringBefore('%') + "/" + address.prefixLength
                }
            } + link.routes.mapNotNull { route ->
                // Connected prefixes can be absent from linkAddresses (e.g.
                // stacked links). Gateways and default routes are not subnets.
                route.destination.takeIf {
                    route.gateway?.isAnyLocalAddress != false && it.prefixLength > 0
                }?.toString()
            }
        }
    }.distinct().sorted()
}
