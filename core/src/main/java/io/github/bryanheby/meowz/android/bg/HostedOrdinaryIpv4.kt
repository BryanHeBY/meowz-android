package io.github.bryanheby.meowz.android.bg

/** Accept plain, complete IPv4 TCP/UDP frames with unambiguous socket tuples. */
internal fun ordinaryIpv4Tuple(frame: ByteArray): TunFlowTuple? {
    if (frame.size !in 28..1500 || frame[0].toInt() != 0x45 || frame[6].toInt() and 0x80 != 0) return null
    val tuple = TunFlowTuple.read(frame) ?: return null
    if (tuple.protocol == 17 && frame.u16(24) != frame.size - 20) return null
    if (tuple.protocol == 6 && ((frame[32].toInt() ushr 4) and 15) * 4 !in 20..(frame.size - 20)) return null
    return tuple
}

/** A numeric IPv4 destination in ordinary globally scoped unicast. */
internal fun ordinaryIpv4Destination(address: ByteArray, port: Int): Boolean {
    if (address.size != 4 || port !in 1..65535 || port == 53 || port == 853) return false
    val a = address[0].toInt() and 0xff
    val b = address[1].toInt() and 0xff
    val c = address[2].toInt() and 0xff
    return when {
        a == 0 || a == 10 || a == 127 || a >= 224 -> false
        a == 100 && b in 64..127 -> false
        a == 169 && b == 254 -> false
        a == 172 && b in 16..31 -> false
        a == 192 && b == 0 && (c == 0 || c == 2) -> false
        a == 192 && b == 88 && c == 99 -> false
        a == 192 && b == 168 -> false
        a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)) -> false
        a == 203 && b == 0 && c == 113 -> false
        else -> true
    }
}

/** A private address for the internal stack only, never written to the TUN or a socket. */
internal fun ordinaryStackAddress(handle: Long): ByteArray? {
    if (handle !in 1L..0x1fffeL) return null
    return byteArrayOf(198.toByte(), (18 + (handle shr 16)).toByte(),
        (handle shr 8).toByte(), handle.toByte())
}

/** This lane only admits complete, option-free IPv4 frames. */
internal fun ordinaryReaddress(frame: ByteArray, source: Boolean, address: ByteArray): ByteArray {
    val packet = frame.copyOf()
    val protocol = packet[9].toInt() and 0xff
    address.copyInto(packet, if (source) 12 else 16)
    packet.writeU16(10, 0)
    packet.writeU16(10, checksum(packet.words(0, 20)))
    val at = if (protocol == 6) 36 else 26
    packet.writeU16(at, 0)
    val length = packet.size - 20
    val pseudoHeader = packet.words(12, 20) + protocol + length
    val transport = checksum(pseudoHeader + packet.words(20, packet.size))
    packet.writeU16(at, if (transport == 0 && protocol == 17) 0xffff else transport)
    return packet
}

private fun ByteArray.words(from: Int, end: Int): Int {
    var sum = 0
    var at = from
    while (at + 1 < end) {
        sum += u16(at)
        at += 2
    }
    if (at < end) sum += (this[at].toInt() and 0xff) shl 8
    return sum
}

private fun checksum(words: Int): Int {
    var sum = words
    while (sum > 0xffff) sum = (sum and 0xffff) + (sum ushr 16)
    return sum.inv() and 0xffff
}

private fun ByteArray.writeU16(at: Int, value: Int) {
    this[at] = (value ushr 8).toByte()
    this[at + 1] = value.toByte()
}

private fun ByteArray.u16(at: Int) =
    ((this[at].toInt() and 0xff) shl 8) or (this[at + 1].toInt() and 0xff)
