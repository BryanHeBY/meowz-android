package org.rusttier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedLanRoutingTest {
    private val signed = checkNotNull(HostedRoutePlan.parse(
        mtu = 1500,
        addresses = listOf("10.24.4.8/16"),
        routes = listOf("10.24.0.0/16", "10.24.9.0/24", "172.28.6.0/24"),
        dnsRequested = false,
    ))
    private val key = HostedRouteKey(1, 2, 3)
    private val wifi = HostedPhysicalLan(setOf(prefix("10.24.9.0/24")), setOf(prefix("10.24.9.2/32")))

    @Test
    fun `a narrower LAN is cut out without taking the rest of the signed routes`() {
        val lan = wifi.copy(routes = wifi.routes + prefix("10.24.11.0/24") + prefix("fd00::/64"))
        val effective = checkNotNull(signed.forPhysicalLan(lan))

        assertEquals(signed.addresses, effective.addresses)
        assertEquals(signed.mtu, effective.mtu)
        assertTrue(effective.routes.none { route -> lan.routes.any(route::overlaps) })
        assertTrue(prefix("172.28.6.0/24") in effective.routes)
        assertFalse(prefix("10.24.9.0/24") in effective.routes)
        for (thirdOctet in 0..255) {
            val address = prefix("10.24.$thirdOctet.17/32").address()
            assertEquals("10.24.$thirdOctet.17", thirdOctet !in setOf(9, 11),
                effective.routes.any { it.contains(address) })
        }
    }

    @Test
    fun `a more specific RT route wins within a physical LAN and the rest of the LAN stays local`() {
        val plan = checkNotNull(HostedRoutePlan.parse(
            1500, listOf("10.24.4.8/16"),
            listOf("10.24.0.0/16", "10.24.9.0/24", "10.24.9.128/25"), dnsRequested = false,
        ))
        val effective = checkNotNull(plan.forPhysicalLan(wifi))

        assertEquals(setOf(prefix("10.24.9.128/25")), effective.routes.filter { route ->
            wifi.routes.any(route::overlaps)
        }.toSet())
        assertEquals(HostedRouteVerdict.Installed, HostedRouteAdmission.check(
            key, plan, evidence(wifi, effective.routes + prefix("0.0.0.0/0")),
        ))
    }

    @Test
    fun `splitting a broad RT route does not let it beat a second physical route`() {
        val broadRoute = checkNotNull(HostedRoutePlan.parse(
            1500, listOf("10.24.4.8/16"), listOf("10.24.0.0/16"), dnsRequested = false,
        ))
        val lan = wifi.copy(routes = wifi.routes + prefix("10.24.0.0/20"))
        val effective = checkNotNull(broadRoute.forPhysicalLan(lan))
        assertTrue(effective.routes.none { route -> lan.routes.any(route::overlaps) })
        assertTrue(effective.routes.any { it.contains(prefix("10.24.16.1/32").address()) })
    }

    @Test
    fun `a local tie skips the route while only a duplicate interface IP rejects the address`() {
        val oneRoute = checkNotNull(HostedRoutePlan.parse(
            1500, listOf("10.24.4.8/16"), listOf("172.28.6.0/24"), dnsRequested = false,
        ))
        val covered = checkNotNull(oneRoute.forPhysicalLan(HostedPhysicalLan(setOf(prefix("172.28.6.0/24")))))
        assertTrue(covered.routes.isEmpty())
        assertEquals(oneRoute.addresses, covered.addresses)

        val sameSubnet = HostedPhysicalLan(setOf(prefix("10.24.4.0/24")), setOf(prefix("10.24.4.9/32")))
        assertNotNull(signed.forPhysicalLan(sameSubnet))
        assertNull(signed.forPhysicalLan(sameSubnet.copy(addresses = setOf(prefix("10.24.4.8/32")))))
    }

    @Test
    fun `the same signed offer restores its original routes on a nonoverlapping network`() {
        val clipped = checkNotNull(signed.forPhysicalLan(wifi))
        val nextLan = HostedPhysicalLan(setOf(prefix("192.168.50.0/24")))
        val restored = checkNotNull(signed.forPhysicalLan(nextLan))

        assertEquals(signed, restored)
        assertFalse(clipped.routes == restored.routes)
        assertEquals(HostedRouteVerdict.InstallFailed,
            HostedRouteAdmission.check(key, signed, evidence(nextLan, clipped.routes)))
        assertEquals(HostedRouteVerdict.Installed,
            HostedRouteAdmission.check(key, signed, evidence(nextLan, restored.routes)))
    }

    @Test
    fun `the Android receipt must prove every retained route and the actual LAN exclusion`() {
        val effective = checkNotNull(signed.forPhysicalLan(wifi))
        val receipt = evidence(wifi, effective.routes + prefix("0.0.0.0/0"))

        assertEquals(HostedRouteVerdict.Installed, HostedRouteAdmission.check(key, signed, receipt))
        listOf(
            receipt.copy(routes = receipt.routes - prefix("172.28.6.0/24")),
            receipt.copy(routes = receipt.routes + prefix("10.24.9.128/25")),
            receipt.copy(excludedRoutes = emptySet()),
            receipt.copy(addresses = emptySet()),
            receipt.copy(key = key.copy(physicalNetwork = 4)),
            receipt.copy(physicalLan = wifi.copy(addresses = setOf(prefix("10.24.4.8/32")))),
        ).forEach { assertEquals(HostedRouteVerdict.InstallFailed, HostedRouteAdmission.check(key, signed, it)) }
        assertEquals(HostedRouteVerdict.PermissionDenied,
            HostedRouteAdmission.check(key, signed, receipt.copy(consentGranted = false)))
    }

    private fun evidence(lan: HostedPhysicalLan, routes: Set<HostedPrefix>) =
        HostedInstalledEvidence(
            key = key,
            consentGranted = true,
            ownedVpn = true,
            mtu = signed.mtu,
            addresses = signed.addresses,
            routes = routes,
            excludedRoutes = lan.routes,
            physicalLan = lan,
        )

    private fun prefix(text: String) = checkNotNull(HostedPrefix.parse(text))
}
