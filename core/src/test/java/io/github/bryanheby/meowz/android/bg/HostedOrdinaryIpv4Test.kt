package io.github.bryanheby.meowz.android.bg

import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedOrdinaryIpv4Test {
    @Test fun deniesSpecialAndResolverDestinations() {
        for (address in listOf("172.16.0.1", "100.64.0.1", "127.0.0.1", "198.18.51.2", "224.0.0.1", "::1")) {
            assertFalse(ordinaryIpv4Destination(InetAddress.getByName(address).address, 18492))
        }
        val ordinary = InetAddress.getByName("11.53.41.7").address
        assertTrue(ordinaryIpv4Destination(ordinary, 18492))
        assertFalse(ordinaryIpv4Destination(ordinary, 53))
        assertFalse(ordinaryIpv4Destination(ordinary, 853))
    }

    @Test fun slotVirtualAddressesNeverAliasOrWrap() {
        assertFalse(ordinaryStackAddress(1)!!.contentEquals(ordinaryStackAddress(2)!!))
        assertFalse(ordinaryStackAddress(0xfffe)!!.contentEquals(ordinaryStackAddress(0x1fffe)!!))
        assertNull(ordinaryStackAddress(0))
        assertNull(ordinaryStackAddress(0x1ffff))
    }

    @Test fun rewritesOnlyInternalAddressAndPreservesChecksumsOnOddPayload() {
        val frame = ByteArray(29)
        frame[0] = 0x45
        frame[3] = 29
        frame[8] = 64
        frame[9] = 17
        val local = byteArrayOf(10, -13, 0, 1)
        local.copyInto(frame, 12)
        byteArrayOf(11, 53, 41, 7).copyInto(frame, 16)
        frame[20] = 100
        frame[22] = 72
        frame[25] = 9
        frame[28] = 0x77
        assertNotNull(ordinaryIpv4Tuple(frame))

        val translated = ordinaryReaddress(frame, source = true, ordinaryStackAddress(19)!!)
        assertArrayEquals(ordinaryStackAddress(19), translated.copyOfRange(12, 16))
        assertArrayEquals(frame.copyOfRange(16, 20), translated.copyOfRange(16, 20))
        assertTrue(translated[28] == 0x77.toByte())
        assertTrue(sum(translated.copyOfRange(0, 20)) == 65535)
        val pseudoHeader = translated.copyOfRange(12, 20) + byteArrayOf(0, 17, 0, 9)
        assertTrue(sum(pseudoHeader + translated.copyOfRange(20, 29)) == 65535)
        assertArrayEquals(local, frame.copyOfRange(12, 16))
    }

    private fun sum(bytes: ByteArray): Int {
        val padded = if (bytes.size % 2 == 0) bytes else bytes + byteArrayOf(0)
        val words = java.nio.ByteBuffer.wrap(padded).asShortBuffer()
        var total = 0
        while (words.hasRemaining()) total += words.get().toInt() and 65535
        while (total > 65535) total = (total and 65535) + (total ushr 16)
        return total
    }
}
