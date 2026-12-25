package org.rusttier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAddressReadbackTest {
    private fun p(text: String) = checkNotNull(HostedPrefix.parse(text))

    @Test
    fun `native precedence carries IPv4 and IPv6 exclusions to the admission receipt`() {
        val signed = checkNotNull(HostedRoutePlan.parse(
            1500, listOf("10.244.2.5/16", "fd00:244::5/64"),
            listOf("10.32.2.0/25", "10.32.2.7/32", "fd00:32::/80", "fd00:32::7/128"),
            dnsRequested = false,
        ))
        val v4 = p("10.32.2.7/32")
        val v6 = p("fd00:32::7/128")
        val lan = HostedPhysicalLan(
            setOf(p("10.32.2.0/24"), p("fd00:32::/64")),
            setOf(v4, v6),
        )
        val key = HostedRouteKey(1, 2, 3)
        val plan = checkNotNull(signed.forPhysicalLan(lan))
        assertEquals(setOf(v4, v6), plan.additionalLocalExclusions)
        assertFalse(plan.routes.any { it.contains(v4.address()) || it.contains(v6.address()) })
        assertTrue(plan.routes.any { it.contains(p("10.32.2.17/32").address()) })
        assertTrue(plan.routes.any { it.contains(p("fd00:32::17/128").address()) })
        val evidence = HostedInstalledEvidence(
            key = key,
            consentGranted = true,
            ownedVpn = true,
            mtu = 1500,
            addresses = signed.addresses,
            routes = plan.routes + p("0.0.0.0/0"),
            excludedRoutes = lan.routes + plan.additionalLocalExclusions,
            physicalLan = lan,
        )
        assertEquals(HostedRouteVerdict.Installed, HostedRouteAdmission.check(key, signed, evidence))
        assertEquals(HostedRouteVerdict.InstallFailed,
            HostedRouteAdmission.check(key, signed, evidence.copy(excludedRoutes = evidence.excludedRoutes - v6)))
        assertEquals(HostedRouteVerdict.InstallFailed,
            HostedRouteAdmission.check(key, signed, evidence.copy(routes = evidence.routes + v4)))
        assertEquals(HostedRouteVerdict.InstallFailed,
            HostedRouteAdmission.check(key, signed, evidence.copy(excludedRoutes = evidence.excludedRoutes + p("10.32.2.17/32"))))
        assertEquals(HostedRouteVerdict.InstallFailed,
            HostedRouteAdmission.check(key.copy(physicalNetwork = 4), signed, evidence))
    }
}
