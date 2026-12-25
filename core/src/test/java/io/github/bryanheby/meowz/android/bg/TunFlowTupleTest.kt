package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TunFlowTupleTest {
    @Test
    fun `keeps the original IPv4 UDP socket tuple behind IP options`() {
        val packet = ByteArray(32)
        packet[0] = 0x46
        packet[3] = 32
        packet[9] = 17
        byteArrayOf(10, 23, 0, 1, 172.toByte(), 28, 6, 8).copyInto(packet, 12)
        packet[24] = 4
        packet[25] = 1
        packet[27] = 53
        val tuple = requireNotNull(TunFlowTuple.read(packet))
        assertEquals(17, tuple.protocol)
        assertArrayEquals(byteArrayOf(10, 23, 0, 1), tuple.source)
        assertArrayEquals(byteArrayOf(172.toByte(), 28, 6, 8), tuple.destination)
        assertEquals(1025, tuple.sourcePort)
        assertEquals(53, tuple.destinationPort)
    }

    @Test
    fun `extracts a TCP socket after IPv6 destination options`() {
        val packet = ByteArray(68)
        packet[0] = 0x60
        packet[5] = 28
        packet[6] = 60
        packet[23] = 1
        packet[39] = 2
        packet[40] = 6
        packet[48] = 4
        packet[51] = 80
        val tuple = requireNotNull(TunFlowTuple.read(packet))
        assertEquals(6, tuple.protocol)
        assertEquals(1, tuple.source.last().toInt())
        assertEquals(2, tuple.destination.last().toInt())
        assertEquals(1024, tuple.sourcePort)
        assertEquals(80, tuple.destinationPort)
    }

    @Test
    fun `no owner query for IPv4 fragments or truncated transports`() {
        val packet = ByteArray(28)
        packet[0] = 0x45
        packet[3] = 28
        packet[6] = 0x20
        packet[9] = 17
        packet[20] = 4
        packet[23] = 53
        assertNull(TunFlowTuple.read(packet))
        packet[6] = 0
        assertNull(TunFlowTuple.read(packet.copyOf(25)))
    }

    @Test
    fun `an IPv6 fragment header cannot choose a package`() {
        val packet = ByteArray(68)
        packet[0] = 0x60
        packet[5] = 28
        packet[6] = 44
        packet[40] = 17
        packet[48] = 4
        packet[51] = 53
        assertNull(TunFlowTuple.read(packet))
    }
}
