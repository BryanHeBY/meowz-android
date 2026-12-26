package io.github.bryanheby.meowz.android.bg

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import org.rusttier.android.HostedMoonSocketStages

/** Protect and bind sockets when RT requests a new physical binding. */
internal class MeowzHostedUnderlay(
    private val service: VpnService,
    private val connections: ConnectivityManager,
    private val currentNetwork: () -> Network?,
    private val ownerCurrent: () -> Boolean,
) {
    private val firstBinding = AtomicBoolean()
    private val firstRejection = AtomicBoolean()

    enum class Stage(val wire: String) {
        OwnerChanged("owner_or_network_changed"), ProtectRejected("protect_rejected"),
        Protected("protected"), BindFailed("bind_failed"), Bound("bound"),
        LinkUnavailable("link_unavailable"), NoUsableIpv4("no_usable_ipv4"),
        PlatformError("platform_error"), Ready("ready"),
    }

    fun bind(fd: Int, binding: Long, observe: ((Stage) -> Unit)? = null): String? = runCatching {
        bindCurrent(fd, binding, observe)
    }.getOrElse { rejected(Stage.PlatformError, observe) }

    private fun bindCurrent(fd: Int, binding: Long, observe: ((Stage) -> Unit)?): String? {
        val physical = currentNetwork() ?: return rejected(Stage.LinkUnavailable, observe)
        if (binding <= 0 || !isCurrent(physical)) return rejected(Stage.OwnerChanged, observe)
        val egress = connections.getLinkProperties(physical)?.underlayLinks()?.egress
            ?: return rejected(Stage.LinkUnavailable, observe)
        val protected = runCatching { service.protect(fd) }.getOrDefault(false)
        if (observe != null) HostedMoonSocketStages.recordProtect(protected)
        if (!protected) return rejected(Stage.ProtectRejected, observe)
        observe?.invoke(Stage.Protected)
        val bound = runCatching {
            ParcelFileDescriptor.fromFd(fd).use {
                val socketBind = runCatching { physical.bindSocket(it.fileDescriptor) }
                if (observe != null) HostedMoonSocketStages.recordBind(socketBind.isSuccess)
                socketBind.getOrThrow()
            }
        }.isSuccess
        if (!bound) return rejected(Stage.BindFailed, observe)
        observe?.invoke(Stage.Bound)
        val links = connections.getLinkProperties(physical) ?: return rejected(Stage.LinkUnavailable, observe)
        if (links.underlayLinks().egress != egress) return rejected(Stage.OwnerChanged, observe)
        val addresses = links.linkAddresses
            .map { it.address }.filterIsInstance<Inet4Address>()
            .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress || it.isAnyLocalAddress || it.isMulticastAddress }
            .mapNotNull { it.hostAddress }.distinct()
        if (addresses.isEmpty()) return rejected(Stage.NoUsableIpv4, observe)
        if (!isCurrent(physical)) return rejected(Stage.OwnerChanged, observe)
        if (firstBinding.compareAndSet(false, true)) {
            android.util.Log.i("MeowzHostedUnderlay", "protected_and_bound net=${physical.networkHandle} iface=${links.interfaceName}")
        }
        return JSONArray(addresses).toString()
    }

    private fun rejected(stage: Stage, observe: ((Stage) -> Unit)?): String? {
        observe?.invoke(stage)
        if (firstRejection.compareAndSet(false, true)) {
            android.util.Log.w("MeowzHostedUnderlay", "rejected stage=${stage.wire} net=${currentNetwork()?.networkHandle}")
        }
        return null
    }

    fun isCurrent(physical: Network): Boolean {
        val capabilities = connections.getNetworkCapabilities(physical) ?: return false
        return ownerCurrent() && currentNetwork() == physical &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }
}
