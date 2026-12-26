package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.HostedPhysicalLan
import org.rusttier.android.HostedPrefix
import org.rusttier.android.HostedRoutePlan

/** Pair the public SDK planner with the host's real shared-TUN installation check. */
class HostedLanRoutingTest {
    private fun prefix(text: String) = requireNotNull(HostedPrefix.parse(text))
    private val transport = prefix("172.19.0.1/30")
    private val proxy = prefix("0.0.0.0/0")
    private val wifi = HostedPhysicalLan(setOf(prefix("10.24.9.0/24")), setOf(prefix("10.24.9.2/32")))
    private val signed = requireNotNull(HostedRoutePlan.parse(
        1500, listOf("10.24.4.8/16"), listOf("10.24.0.0/16", "10.24.9.0/24", "172.28.6.0/24"),
        dnsRequested = false,
    ))

    private fun HostedRoutePlan.accepts(
        lan: HostedPhysicalLan,
        installed: Set<HostedPrefix> = routes,
        excluded: Set<HostedPrefix> = lan.routes + additionalLocalExclusions,
    ): Boolean = HostedTunInstallationExpectation(
        this, transport, withProxy = true, replacedInterface = "tun0", physicalLan = lan.routes,
    ).matches("tun1", mtu, addresses + transport, installed + proxy, excluded)

    @Test fun overlappingLanCutsOnlyLocalRoutesAndRequiresExclusionOnTheNewTun() {
        val lan = wifi.copy(routes = wifi.routes + prefix("10.24.11.0/24"))
        val effective = requireNotNull(signed.forPhysicalLan(lan))
        assertEquals(signed.addresses, effective.addresses)
        assertEquals(signed.mtu, effective.mtu)
        for (octet in 0..255) {
            val address = prefix("10.24.$octet.17/32").address()
            assertEquals("10.24.$octet.17", octet != 9 && octet != 11, effective.routes.any { it.contains(address) })
        }
        assertTrue(effective.accepts(lan))
        assertFalse(effective.accepts(lan, installed = effective.routes - prefix("172.28.6.0/24")))
        assertFalse(effective.accepts(lan, installed = effective.routes + prefix("10.24.9.128/25")))
        assertFalse(effective.accepts(lan, excluded = emptySet()))
    }

    @Test fun handoffRejectsOldClippedRoutesAndReinstallsTheSignedOffer() {
        val old = requireNotNull(signed.forPhysicalLan(wifi))
        val next = HostedPhysicalLan(setOf(prefix("192.168.50.0/24")))
        val restored = requireNotNull(signed.forPhysicalLan(next))
        assertEquals(signed, restored)
        assertFalse(restored.accepts(next, installed = old.routes))
        assertTrue(restored.accepts(next))
    }

    @Test fun onlyDuplicateAddressesRejectAnOtherwiseUsableOffer() {
        val sameSubnet = HostedPhysicalLan(setOf(prefix("10.24.4.0/24")), setOf(prefix("10.24.4.9/32")))
        assertNotNull(signed.forPhysicalLan(sameSubnet))
        assertNull(signed.forPhysicalLan(sameSubnet.copy(addresses = setOf(prefix("10.24.4.8/32")))))
    }

    @Test fun specificRtRoutesWinButLocalAddressesStayExcludedInBothFamilies() {
        val offer = requireNotNull(HostedRoutePlan.parse(
            1500, listOf("10.244.2.5/16", "fd00:244::5/64"),
            listOf("10.32.2.0/25", "10.32.2.7/32", "fd00:32::/80", "fd00:32::7/128"),
            dnsRequested = false,
        ))
        val v4 = prefix("10.32.2.7/32")
        val v6 = prefix("fd00:32::7/128")
        val lan = HostedPhysicalLan(setOf(prefix("10.32.2.0/24"), prefix("fd00:32::/64")), setOf(v4, v6))
        val plan = requireNotNull(offer.forPhysicalLan(lan))
        assertEquals(setOf(v4, v6), plan.additionalLocalExclusions)
        assertTrue(plan.routes.any { it.contains(prefix("10.32.2.17/32").address()) })
        assertTrue(plan.routes.any { it.contains(prefix("fd00:32::17/128").address()) })
        assertTrue(plan.accepts(lan))
        assertFalse(plan.accepts(lan, installed = plan.routes + v4))
        assertFalse(plan.accepts(lan, excluded = lan.routes + v4))
    }
}
