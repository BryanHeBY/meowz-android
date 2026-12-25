package io.github.bryanheby.meowz.android.preference

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Provider-neutral local TUN addresses. Saved values are subnet bases, not
 * overlay routes or socket bindings. IPv4 reserves +1 for Android and +2
 * for the existing synthetic DNS endpoint. IPv6 follows profile enablement.
 */
@ConsistentCopyVisibility
data class TunAddressPlan private constructor(
    val ipv4Subnet: String,
    val ipv6Subnet: String,
    val ipv4Address: String,
    val ipv4Prefix: Int,
    val ipv4Dns: String,
    val ipv6Address: String,
    val ipv6Prefix: Int,
) {
    val ipv4Cidr: String get() = "$ipv4Address/$ipv4Prefix"
    val ipv6Cidr: String get() = "$ipv6Address/$ipv6Prefix"

    /** Default routes alone do not establish a conflicting directly connected subnet. */
    fun firstConflict(attachedCidrs: Iterable<String>, ipv6Enabled: Boolean = true): String? {
        val local4 = checkNotNull(parseNetwork(ipv4Subnet))
        val local6 = checkNotNull(parseNetwork(ipv6Subnet))
        return attachedCidrs.firstOrNull { cidr ->
            val attached = parseNetwork(cidr, maskHostBits = true)
            attached != null && attached.prefix != 0 &&
                (attached.overlaps(local4) || (ipv6Enabled && attached.overlaps(local6)))
        }
    }

    companion object {
        const val DEFAULT_IPV4_SUBNET = "172.19.0.0/30"
        const val DEFAULT_IPV6_SUBNET = "fdfe:dcba:9876::/126"

        val DEFAULT: TunAddressPlan = checkNotNull(parse(DEFAULT_IPV4_SUBNET, DEFAULT_IPV6_SUBNET))

        /** Only network-aligned RFC1918 IPv4 and local IPv6 ULA ranges are allowed. */
        fun parse(ipv4: String, ipv6: String): TunAddressPlan? {
            val v4 = parseNetwork(ipv4)?.takeIf {
                it.bytes.size == 4 && it.prefix <= 30 && it.isPrivateV4()
            } ?: return null
            val v6 = parseNetwork(ipv6)?.takeIf {
                it.bytes.size == 16 && it.prefix in 7..126 && (it.bytes[0].toInt() and 0xfe) == 0xfc
            } ?: return null
            return TunAddressPlan(
                ipv4Subnet = v4.cidr(),
                ipv6Subnet = v6.cidr(),
                ipv4Address = formatAddress(v4.host(1)),
                ipv4Prefix = v4.prefix,
                ipv4Dns = formatAddress(v4.host(2)),
                ipv6Address = formatAddress(v6.host(1)),
                ipv6Prefix = v6.prefix,
            )
        }

        fun validIpv4Subnet(value: String): Boolean = parse(value, DEFAULT_IPV6_SUBNET) != null

        fun validIpv6Subnet(value: String): Boolean = parse(DEFAULT_IPV4_SUBNET, value) != null
    }
}

private class Network(val bytes: ByteArray, val prefix: Int) {
    fun cidr() = formatAddress(bytes) + "/$prefix"

    fun host(offset: Int): ByteArray = bytes.copyOf().apply {
        // All accepted networks have enough host bits for these offsets.
        this[lastIndex] = (this[lastIndex].toInt() or offset).toByte()
    }

    fun isPrivateV4(): Boolean = when (bytes[0].toInt() and 0xff) {
        10 -> prefix >= 8
        172 -> prefix >= 12 && (bytes[1].toInt() and 0xf0) == 16
        192 -> prefix >= 16 && (bytes[1].toInt() and 0xff) == 168
        else -> false
    }

    fun overlaps(other: Network): Boolean {
        if (bytes.size != other.bytes.size) return false
        val common = minOf(prefix, other.prefix)
        return bytes.indices.all { i ->
            ((bytes[i].toInt() xor other.bytes[i].toInt()) and byteMask(common, i)) == 0
        }
    }
}

private fun parseNetwork(raw: String, maskHostBits: Boolean = false): Network? {
    if (raw.length > 72) return null
    val cidr = raw.trim()
    val slash = cidr.indexOf('/')
    if (slash <= 0 || slash != cidr.lastIndexOf('/')) return null
    val prefixText = cidr.substring(slash + 1)
    if (prefixText.length !in 1..3 || prefixText.any { it !in '0'..'9' }) return null
    val prefix = prefixText.toInt()
    val host = cidr.substring(0, slash)
    val bytes = if (':' in host) {
        // A colon and only ASCII hexadecimal syntax cannot be a DNS name.
        if (host.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' }) return null
        (runCatching { InetAddress.getByName(host) }.getOrNull() as? Inet6Address)?.address ?: return null
    } else {
        val octets = host.split('.')
        if (octets.size != 4) return null
        ByteArray(4) { i ->
            val part = octets[i]
            if (part.length !in 1..3 || part.any { it !in '0'..'9' } ||
                (part.length > 1 && part[0] == '0')
            ) return null
            val n = part.toInt()
            if (n > 255) return null
            n.toByte()
        }
    }
    if (prefix !in 0..bytes.size * 8) return null
    for (i in bytes.indices) {
        val masked = (bytes[i].toInt() and byteMask(prefix, i)).toByte()
        if (!maskHostBits && masked != bytes[i]) return null
        bytes[i] = masked
    }
    return Network(bytes, prefix)
}

private fun byteMask(prefix: Int, index: Int): Int =
    (0xff shl (8 - (prefix - index * 8).coerceIn(0, 8))) and 0xff

private fun formatAddress(bytes: ByteArray): String {
    if (bytes.size == 4) return bytes.joinToString(".") { (it.toInt() and 0xff).toString() }
    val words = IntArray(8) { i ->
        ((bytes[i * 2].toInt() and 0xff) shl 8) or (bytes[i * 2 + 1].toInt() and 0xff)
    }
    var best = -1
    var longest = 1
    var i = 0
    while (i < words.size) {
        if (words[i] != 0) {
            i++
        } else {
            val start = i
            while (i < words.size && words[i] == 0) i++
            if (i - start > longest) {
                best = start
                longest = i - start
            }
        }
    }
    if (best < 0) return words.joinToString(":") { it.toString(16) }
    val before = words.sliceArray(0 until best).joinToString(":") { it.toString(16) }
    val after = words.sliceArray(best + longest until words.size).joinToString(":") { it.toString(16) }
    return "$before::$after"
}
