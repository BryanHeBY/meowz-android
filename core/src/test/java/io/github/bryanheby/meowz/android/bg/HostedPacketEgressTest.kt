package io.github.bryanheby.meowz.android.bg

import java.net.Inet4Address
import java.net.Inet6Address
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.HostedPrefix

class HostedPacketEgressTest {
    private val uid = 10211
    private val app = "io.meowz.fixture.sender"

    @Test fun ownerMustBeKnownUniqueAndConsistent() {
        val name = exclusiveHostedPackage(uid, arrayOf(app)) { uid to null }
        assertEquals(app, name)
        assertNull(exclusiveHostedPackage(uid, null) { error("package list unknown") })
        assertNull(exclusiveHostedPackage(-1, arrayOf(app)) { error("UID unknown") })
        assertNull(exclusiveHostedPackage(uid, arrayOf(app, "io.meowz.fixture.other")) { error("UID shared") })
        assertNull(exclusiveHostedPackage(uid, arrayOf(app)) { (uid + 1) to null })
        assertNull(exclusiveHostedPackage(uid, arrayOf(app)) { null to null })
        assertNull(exclusiveHostedPackage(uid, arrayOf(app)) { uid to "io.meowz.fixture.shared" })
    }

    @Test fun managedRefusalNeverBecomesProxy() {
        assertEquals(HostedPacketEgress.Discard, hostedPacketEgress(managed = true, proxy = true) { false })
        assertEquals(HostedPacketEgress.Discard, hostedPacketEgress(managed = true, proxy = false) { false })
        assertEquals(HostedPacketEgress.RustTier, hostedPacketEgress(managed = true, proxy = true) { true })
        assertEquals(HostedPacketEgress.Proxy, hostedPacketEgress(managed = false, proxy = true) {
            error("unclaimed destination does not require a RustTier owner")
        })
        assertEquals(HostedPacketEgress.Discard, hostedPacketEgress(managed = false, proxy = false) { true })
    }

    @Test fun mappedRepliesReachTheirLaneWithOrWithoutWifiOverlap() {
        var replies = 0
        for (lan in listOf(emptySet(), setOf(prefix("10.10.10.0/24")))) {
            for (protocol in listOf(6, 17)) {
                val packet = relayReply(protocol = protocol)
                assertNull(hostedPacketRoute(packet, emptySet(), lan) {
                    replies++
                    true
                })
            }
        }
        assertEquals(4, replies)
    }

    @Test fun ordinaryTrafficStillUsesLanExclusionAndTheEffectiveRtRoute() {
        val packet = relayReply(sourcePort = 41001)
        val lan = setOf(prefix("10.10.10.0/24"))
        assertNull(hostedPacketRoute(packet, emptySet(), lan) { false })
        assertEquals(HostedPacketRoute.Managed,
            hostedPacketRoute(packet, setOf(prefix("10.10.10.27/32")), lan) { false })
        assertEquals(HostedPacketRoute.Unclaimed,
            hostedPacketRoute(packet, emptySet(), emptySet()) { false })
    }

    @Test fun directLanWinsAnEqualOrLongerPrefixAndNeverFallsThroughToOrdinaryEgress() {
        val packet = relayReply(sourcePort = 41001)
        val lan = setOf(prefix("10.10.10.0/24"))
        for (rt in listOf("10.0.0.0/8", "10.10.10.0/24")) {
            assertNull(hostedPacketRoute(packet, setOf(prefix(rt)), lan) { false })
        }
        assertEquals(HostedPacketRoute.Managed,
            hostedPacketRoute(packet, setOf(prefix("10.0.0.0/8"), prefix("10.10.10.27/32")), lan) { false })
    }

    @Test fun aClaimedReplyCannotFallThroughToManagedOrOrdinaryTraffic() {
        val packet = relayReply()
        val route = setOf(prefix("10.10.10.27/32"))
        val lan = setOf(prefix("10.10.10.0/24"))
        // Only the SDK knows whether a claimed reply was queued, rejected or retired.
        assertNull(hostedPacketRoute(packet, route, lan) { true })
        assertNull(hostedPacketRoute(packet, route, emptySet()) { true })
        assertNull(hostedPacketRoute(packet, emptySet(), emptySet()) { true })
    }

    @Test fun rejectsMalformedIpv4BeforeDestinationClassification() {
        val frame = ByteArray(20).apply {
            this[0] = 0x45
            this[3] = 20
            this[16] = 10
            this[19] = 42
        }
        assertEquals("10.0.0.42", hostedPacketDestination(frame)?.hostAddress)
        assertNull(hostedPacketDestination(frame.copyOf(21)))
        assertNull(hostedPacketRoute(frame.copyOf(21), emptySet(), emptySet()) {
            error("malformed packet cannot reach the mapping lane")
        })
        frame[0] = 0x46
        assertNull(hostedPacketDestination(frame))
    }

    @Test fun ipv6CannotAliasAnIpv4ManagedRoute() {
        val frame = ByteArray(40).apply {
            this[0] = 0x60
            this[34] = -1
            this[35] = -1
            this[36] = 10
            this[39] = 42
        }
        assertNull(hostedPacketDestination(frame))
        frame[24] = 0x20
        assertTrue(hostedPacketDestination(frame) is Inet6Address)
        frame[5] = 1
        assertNull(hostedPacketDestination(frame))
    }

    private companion object {
        fun prefix(cidr: String) = checkNotNull(HostedPrefix.parse(cidr))
        val relayAddress = prefix("172.19.0.1/32").address() as Inet4Address

        fun relayReply(protocol: Int = 6, sourcePort: Int = 41000): ByteArray =
            ByteArray(if (protocol == 6) 40 else 28).apply {
                this[0] = 0x45
                this[3] = size.toByte()
                this[9] = protocol.toByte()
                relayAddress.address.copyInto(this, 12)
                prefix("10.10.10.27/32").address().address.copyInto(this, 16)
                this[20] = (sourcePort shr 8).toByte()
                this[21] = sourcePort.toByte()
            }
    }
}
