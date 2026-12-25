package io.github.bryanheby.meowz.android.bg

/** Original outbound TUN tuple, before the hosted owner rewrites the source or destination. */
internal class TunFlowTuple(
    val protocol: Int,
    val source: ByteArray,
    val sourcePort: Int,
    val destination: ByteArray,
    val destinationPort: Int,
) {
    companion object {
        private const val TCP = 6
        private const val UDP = 17

        fun read(packet: ByteArray): TunFlowTuple? {
            if (packet.isEmpty()) return null
            val raw = when (packet.unsigned(0) ushr 4) {
                4 -> ipv4(packet)
                6 -> ipv6(packet)
                else -> null
            } ?: return null
            val transportSize = when (raw.protocol) {
                TCP -> 20
                UDP -> 8
                else -> return null
            }
            if (raw.transport > packet.size - transportSize) return null
            val sourcePort = packet.u16(raw.transport)
            val destinationPort = packet.u16(raw.transport + 2)
            if (sourcePort == 0 || destinationPort == 0) return null
            return TunFlowTuple(
                raw.protocol,
                packet.copyOfRange(raw.source, raw.destination),
                sourcePort,
                packet.copyOfRange(raw.destination, raw.destination + raw.addressSize),
                destinationPort,
            )
        }

        private data class Layout(val protocol: Int, val source: Int, val destination: Int,
                                  val addressSize: Int, val transport: Int)

        private fun ipv4(packet: ByteArray): Layout? {
            if (packet.size < 20 || packet.u16(2) != packet.size || packet.u16(6) and 0x3fff != 0) return null
            val header = (packet.unsigned(0) and 0x0f) * 4
            if (header < 20 || header > packet.size) return null
            return Layout(packet.unsigned(9), 12, 16, 4, header)
        }

        private fun ipv6(packet: ByteArray): Layout? {
            if (packet.size < 40 || packet.u16(4) != packet.size - 40) return null
            // InetAddress.getByAddress canonicalizes mapped addresses to IPv4.
            // A raw IPv6 packet must never query the owner of an IPv4 socket.
            if (packet.isMappedIpv4(8) || packet.isMappedIpv4(24)) return null
            var protocol = packet.unsigned(6)
            var transport = 40
            while (protocol == 0 || protocol == 43 || protocol == 60) {
                if (transport > packet.size - 8) return null
                // When Segments Left is nonzero, the final destination can differ from
                // the base-header address used for the owner lookup and dispatch.
                if (protocol == 43 && packet.unsigned(transport + 3) != 0) return null
                protocol = packet.unsigned(transport)
                transport += (packet.unsigned(transport + 1) + 1) * 8
                if (transport > packet.size) return null
            }
            // Fragments and unsupported headers cannot reliably identify the app socket.
            return Layout(protocol, 8, 24, 16, transport)
        }

        private fun ByteArray.isMappedIpv4(start: Int): Boolean =
            (start until start + 10).all { this[it] == 0.toByte() } && u16(start + 10) == 0xffff

        private fun ByteArray.unsigned(index: Int): Int = this[index].toInt() and 0xff
        private fun ByteArray.u16(index: Int): Int = (unsigned(index) shl 8) or unsigned(index + 1)
    }
}
