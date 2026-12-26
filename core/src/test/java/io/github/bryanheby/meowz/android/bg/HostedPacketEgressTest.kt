package io.github.bryanheby.meowz.android.bg

import java.io.Closeable
import java.net.Inet4Address
import java.net.Inet6Address
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.HostedPortActorLaneSlot
import org.rusttier.android.HostedPortReplyScope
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
        val lane = MappingLane()
        for (lan in listOf(emptySet(), setOf(prefix("10.10.10.0/24")))) {
            for (protocol in listOf(6, 17)) {
                val packet = relayReply(protocol = protocol)
                assertNull(hostedPacketRoute(packet, emptySet(), lan) { lane.consume(packet) })
            }
        }
        assertEquals(4, lane.replies)
    }

    @Test fun ordinaryTrafficStillUsesLanExclusionAndTheEffectiveRtRoute() {
        val lane = MappingLane()
        val packet = relayReply(sourcePort = 41001)
        val lan = setOf(prefix("10.10.10.0/24"))
        assertNull(hostedPacketRoute(packet, emptySet(), lan) { lane.consume(packet) })
        assertEquals(HostedPacketRoute.Managed,
            hostedPacketRoute(packet, setOf(prefix("10.10.10.27/32")), lan) { lane.consume(packet) })
        assertEquals(HostedPacketRoute.Unclaimed,
            hostedPacketRoute(packet, emptySet(), emptySet()) { lane.consume(packet) })
        assertEquals(0, lane.replies)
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

    @Test fun rejectedOrRetiredMappedRepliesNeverFallThrough() {
        val lane = MappingLane(reject = true)
        val packet = relayReply()
        val route = setOf(prefix("10.10.10.27/32"))
        val lan = setOf(prefix("10.10.10.0/24"))
        assertNull(hostedPacketRoute(packet, route, lan) { lane.consume(packet) })
        assertEquals(1, lane.replies)
        lane.retire()
        assertNull(hostedPacketRoute(packet, route, lan) { lane.consume(packet) })
        assertEquals(1, lane.replies)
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

    private class MappingLane(private val reject: Boolean = false) {
        private val slot = HostedPortActorLaneSlot<Closeable>()
        private val plan = HostedPortActorLaneSlot.Plan(
            current = { true }, open = { Closeable {} }, skip = { false }, fence = {},
            replyScope = HostedPortReplyScope(relayAddress, setOf(41000), setOf(41000)),
        )
        private var active: Closeable? = run {
            check(slot.stage(plan) && slot.arm(plan))
            checkNotNull(slot.reconcile())
        }
        var replies = 0
            private set

        fun consume(packet: ByteArray): Boolean = slot.consumeReply(packet) {
            if (active != null) {
                replies++
                check(!reject)
            }
        }

        fun retire() {
            check(slot.retire(plan))
            active = slot.reconcile()
            check(active == null)
        }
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
