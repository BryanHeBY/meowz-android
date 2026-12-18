package io.github.bryanheby.meowz.android.bg

import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.net.Inet4Address
import io.github.bryanheby.meowz.android.traffic.TrafficNetwork
import timber.log.Timber

/**
 * Reports the network the engine's sockets go out on each time it changes,
 * until [stop]: the system's default network, which for this app is the VPN
 * itself, so the best one that is not a VPN is tracked instead. Same-handle
 * link properties are separate from the network-selection callback.
 *
 * The registration per API level is shadowsocks-android's
 * `DefaultNetworkListener`, whose quirks it works around.
 */
internal class DefaultNetwork(
    context: Context,
    private val onSelected: (Network) -> Unit = {},
    private val onLinks: (Network, LinkProperties) -> Unit = { _, _ -> },
    private val backgroundCallbacks: Boolean = false,
    private val onNetwork: (Network?, NetworkCapabilities?) -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    @Volatile private var listening = false
    private var callbackThread: HandlerThread? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        // Callbacks run serially on the registered handler or on the system's
        // connectivity thread on API 24–25.
        private val selection = DefaultNetworkSelection(
            isUsable = { capabilities: NetworkCapabilities ->
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            },
            onSelected = onSelected,
            onNetwork = onNetwork,
            onLinks = onLinks,
        )

        // Below API 26 a network's capabilities need not follow its
        // onAvailable, so it is read there.
        override fun onAvailable(network: Network) {
            if (!listening) return
            selection.available(network)
            if (Build.VERSION.SDK_INT < 26) {
                selection.capabilities(network, connectivity.getNetworkCapabilities(network))
                connectivity.getLinkProperties(network)?.let { selection.linkProperties(network, it) }
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (listening) selection.capabilities(network, capabilities)
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            // Android delivers the ordered payload after onAvailable. Do not
            // re-query the framework here or accept the previous default.
            if (listening) selection.linkProperties(network, properties)
        }

        override fun onLost(network: Network) {
            // The network handed over from can be reported lost after the
            // one that took over: that one still carries the traffic.
            if (listening) selection.lost(network)
        }
    }

    // INTERNET and NOT_RESTRICTED on top of the builder's NOT_VPN.
    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        .build()

    @Synchronized
    fun start(): Boolean {
        if (listening) return true
        if (backgroundCallbacks && Build.VERSION.SDK_INT >= 26) {
            callbackThread = HandlerThread("MeowZ network callbacks").apply { start() }
        }
        val handler = Handler(callbackThread?.looper ?: Looper.getMainLooper())
        listening = true
        return try {
            when {
                Build.VERSION.SDK_INT >= 31 -> registerBestMatching(handler)
                // A request, not a listen: it follows the network that wins.
                Build.VERSION.SDK_INT >= 28 -> connectivity.requestNetwork(request, callback, handler)
                Build.VERSION.SDK_INT >= 26 -> connectivity.registerDefaultNetworkCallback(callback, handler)
                else -> connectivity.registerDefaultNetworkCallback(callback)
            }
            true
        } catch (e: RuntimeException) {
            listening = false
            callbackThread?.quitSafely()
            callbackThread = null
            // Too many requests for this uid, or an OEM refusal. Let the owner
            // distinguish registration failure from a registered path waiting
            // for the network's initial payload.
            Timber.w(e, "DefaultNetwork: could not track the default network")
            false
        }
    }

    @TargetApi(31)
    private fun registerBestMatching(handler: Handler) =
        connectivity.registerBestMatchingNetworkCallback(request, callback, handler)

    @Synchronized
    fun stop() {
        listening = false
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            // Never registered: start() was refused.
            Timber.d(e, "DefaultNetwork: nothing to unregister")
        } finally {
            callbackThread?.quitSafely()
            callbackThread = null
        }
    }
}

internal fun LinkProperties.underlayLinks() = UnderlayLinks(
    UnderlayLinks.Egress(
        interfaceName,
        linkAddresses.map { "${it.address.hostAddress}/${it.prefixLength}" }.toSet(),
        routes.map { it.toString() }.toSet(),
    ),
    UnderlayLinks.Dns(
        dnsServers.mapNotNull { it.hostAddress },
        Build.VERSION.SDK_INT >= 28 && isPrivateDnsActive,
        if (Build.VERSION.SDK_INT >= 28) privateDnsServerName else null,
        domains,
    ),
)

/** The transports a logbook entry names a network by, in that order. */
internal fun NetworkCapabilities.transportNames(): List<String> = listOfNotNull(
    "Wi-Fi".takeIf { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) },
    "cellular".takeIf { hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) },
    "Ethernet".takeIf { hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) },
)

internal fun NetworkCapabilities.kindName(): String = transportNames().firstOrNull() ?: "network"

/** A network as logbook entries name it: `Wi-Fi 324`. */
internal fun Network.describe(capabilities: NetworkCapabilities?): String =
    "${capabilities?.kindName() ?: "network"} $this"

/** The network as the traffic ledger labels it ([TrafficNetwork]). */
internal fun NetworkCapabilities.ledgerLabel(): String = when {
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TrafficNetwork.WIFI
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TrafficNetwork.CELLULAR
    hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TrafficNetwork.ETHERNET
    else -> TrafficNetwork.OTHER
}

internal fun LinkProperties.localIpv4Cidrs(): List<String> = routes
    .filter { route ->
        route.gateway?.isAnyLocalAddress != false &&
            route.destination.address is Inet4Address && route.destination.prefixLength > 0
    }
    .map { it.destination.toString() }
    .distinct()
