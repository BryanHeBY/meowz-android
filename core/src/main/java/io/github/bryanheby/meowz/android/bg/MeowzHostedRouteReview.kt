package io.github.bryanheby.meowz.android.bg

import org.rusttier.android.HostedManagedRoute
import org.rusttier.android.HostedPrefix
import org.rusttier.android.HostedRouteKey
import org.rusttier.android.HostedRouteOffer

/** The preview is built from the live SDK route offer before Android or native ACK. */
@ConsistentCopyVisibility
internal data class MeowzHostedRouteReview private constructor(
    val key: HostedRouteKey,
    val network: ULong,
    val revision: ULong,
    val assigned: List<String>,
    val managed: List<HostedManagedRoute>,
) {
    fun matches(current: HostedRouteOffer): Boolean = read(network, current) == this

    fun sameSignedConfiguration(previous: MeowzHostedRouteReview): Boolean =
        network == previous.network && revision == previous.revision && assigned == previous.assigned && managed == previous.managed

    /** A fresh authenticated offer may renew a review on a different physical network. */
    fun permitsReconnection(previous: MeowzHostedRouteReview): Boolean =
        network == previous.network && revision >= previous.revision &&
            assigned == previous.assigned && managed == previous.managed

    companion object {
        fun read(network: ULong, offer: HostedRouteOffer): MeowzHostedRouteReview? = runCatching {
            val signed = offer.signedNetworks.single()
            require(network != 0UL && signed.network == network && signed.revision > 0UL)
            val addresses = signed.assigned.map { value -> privatePrefix(value.substringBefore('/') + "/32") }
            require(addresses.isNotEmpty() && addresses.size == addresses.toSet().size)
            require(signed.assigned.toSet() == offer.advertisedAddresses.toSet())

            val connected = signed.assigned.map { privatePrefix(it).network() }.toSet()
            val destinations = signed.managed.map { route ->
                val destination = privatePrefix(route.destination)
                require(destination == destination.network())
                route.via?.let { value ->
                    val nextHop = privatePrefix("$value/32")
                    require(nextHop !in addresses && connected.any { subnet ->
                        privatePrefix("$value/${subnet.length}").network() == subnet
                    })
                }
                destination
            }
            require(destinations.size == destinations.toSet().size)
            val offered = offer.advertisedRoutes.map { privatePrefix(it).network() }.toSet()
            require(offered.containsAll(destinations) && (destinations + connected).containsAll(offered))
            MeowzHostedRouteReview(
                offer.key, network, signed.revision, signed.assigned.sorted(),
                signed.managed.sortedBy(HostedManagedRoute::destination),
            )
        }.getOrNull()

        private fun privatePrefix(value: String): HostedPrefix {
            val prefix = checkNotNull(HostedPrefix.parse(value))
            // HostedPrefix also supports CGNAT and ULA. Keep the trial's RFC1918 scope.
            val first = value.substringBefore('.').toInt()
            require(first in listOf(10, 172, 192) && prefix.supportedPrivate)
            return prefix
        }
    }
}
