package io.github.bryanheby.meowz.android.bg

import java.net.Inet6Address
import java.net.InetAddress
import org.rusttier.android.HostedPrefix

internal enum class HostedPacketEgress { Discard, RustTier, Proxy }
internal enum class HostedPacketRoute { Managed, Unclaimed }

/** Return the ordinary route only after the installed mapping lane has had first claim. */
internal inline fun hostedPacketRoute(
    packet: ByteArray,
    claimed: Set<HostedPrefix>,
    physicalDirect: Set<HostedPrefix>,
    consumeMappedReply: () -> Boolean,
): HostedPacketRoute? {
    val destination = hostedPacketDestination(packet) ?: return null
    // A managed gateway may preserve a client's source address. The relay's
    // reply can therefore be addressed to a physical LAN without belonging to it.
    if (consumeMappedReply()) return null
    // Match Android's longest-prefix planner even during overlapping LAN refreshes.
    var managed = -1
    for (route in claimed) if (route.length > managed && route.contains(destination)) managed = route.length
    if (physicalDirect.any { it.length >= managed && it.contains(destination) }) return null
    if (managed >= 0) return HostedPacketRoute.Managed
    return HostedPacketRoute.Unclaimed
}

internal fun hostedPacketEgress(
    managed: Boolean,
    proxy: Boolean,
    allowProxy: () -> Boolean = { true },
    allowManaged: () -> Boolean,
): HostedPacketEgress = when {
    managed -> if (allowManaged()) HostedPacketEgress.RustTier else HostedPacketEgress.Discard
    proxy && allowProxy() -> HostedPacketEgress.Proxy
    else -> HostedPacketEgress.Discard
}

/** Check the original packet header before matching any route. */
internal fun hostedPacketDestination(packet: ByteArray): InetAddress? {
    if (packet.isEmpty()) return null
    return when (packet[0].toInt() and 0xf0) {
        0x40 -> {
            if (packet.size < 20) return null
            val headerSize = (packet[0].toInt() and 0xf) * 4
            if (headerSize !in 20..packet.size || packet.u16(2) != packet.size) return null
            InetAddress.getByAddress(packet.copyOfRange(16, 20))
        }
        0x60 -> {
            if (packet.size < 40 || packet.u16(4) != packet.size - 40) return null
            val bytes = packet.copyOfRange(24, 40)
            // An IPv4-mapped address in a raw IPv6 frame is not a signed IPv4 route.
            if (bytes[10] == (-1).toByte() && bytes[11] == (-1).toByte() &&
                (0 until 10).all { bytes[it] == 0.toByte() }) return null
            Inet6Address.getByAddress(null, bytes, -1)
        }
        else -> null
    }
}

private fun ByteArray.u16(index: Int): Int =
    ((this[index].toInt() and 0xff) shl 8) or (this[index + 1].toInt() and 0xff)

/** A package declaring sharedUserId is ambiguous even when only one member is installed. */
internal fun exclusiveHostedPackage(
    uid: Int,
    packageNames: Array<String>?,
    packageIdentity: (String) -> Pair<Int?, String?>,
): String? {
    if (uid < 0) return null
    val name = packageNames?.singleOrNull() ?: return null
    val (packageUid, sharedUserId) = packageIdentity(name)
    return name.takeIf { packageUid == uid && sharedUserId == null }
}
