package org.rusttier.android

import io.github.bryanheby.meowz.android.bg.HostedPacketEgress
import io.github.bryanheby.meowz.android.bg.hostedPacketEgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedProxyIngressTest {
    @Test fun fullProxyQueueRetainsOnePacketAndTheRtLaneCanProgress() {
        val ingress = HostedProxyIngress()
        var busy = true
        val submissions = mutableListOf<Int>()
        val rt = mutableListOf<Int>()
        fun submit(packet: ByteArray): Int {
            submissions += packet[0].toInt()
            return if (busy) 0 else 1
        }
        fun egress(id: Int, managed: Boolean) {
            when (hostedPacketEgress(managed, proxy = true) { true }) {
                HostedPacketEgress.Proxy -> ingress.offer(byteArrayOf(id.toByte()), ::submit)
                HostedPacketEgress.RustTier -> rt += id
                HostedPacketEgress.Discard -> Unit
            }
        }

        egress(1, managed = false)
        assertTrue(ingress.waiting)
        egress(2, managed = true)
        egress(3, managed = false)
        assertEquals(listOf(2), rt)
        assertEquals(listOf(1), submissions)

        ingress.retry(::submit)
        assertTrue(ingress.waiting)
        busy = false
        ingress.retry(::submit)
        assertFalse(ingress.waiting)
        egress(4, managed = false)
        assertEquals(listOf(1, 1, 1, 4), submissions)
    }

    @Test fun queueRetirementNeverReplaysTheOldPacketToANewQueue() {
        val ingress = HostedProxyIngress()
        ingress.offer(byteArrayOf(1)) { 0 }
        assertTrue(ingress.waiting)
        ingress.clear()
        assertFalse(ingress.waiting)
        ingress.retry { error("Old proxy packet must be discarded") }
        ingress.offer(byteArrayOf(2)) { assertEquals(2.toByte(), it[0]); 1 }
        assertFalse(ingress.waiting)
    }

    @Test fun negativeSubmitAndRetryFenceOnlyTheFailedQueue() {
        for (retry in listOf(false, true)) {
            val ingress = HostedProxyIngress()
            ingress.offer(byteArrayOf(1)) { if (retry) 0 else -1 }
            if (retry) ingress.retry { -1 }
            assertTrue(ingress.rejected)
            assertFalse(ingress.waiting)
            ingress.offer(byteArrayOf(2)) { error("a retired queue cannot accept another packet") }
            assertEquals(HostedPacketEgress.RustTier, hostedPacketEgress(true, true) { true })
            assertEquals(HostedPacketEgress.Discard, hostedPacketEgress(true, true) { false })
            ingress.clear()
            assertFalse(ingress.rejected)
            ingress.offer(byteArrayOf(3)) { assertEquals(3.toByte(), it[0]); 1 }
        }
    }
}
