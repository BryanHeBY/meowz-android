package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.HostedRoutePlan
import org.rusttier.android.perapp.PerAppMode
import org.rusttier.android.perapp.PerAppPolicy

class HostedAppCapturePolicyTest {
    private val proxyApp = "test.a"
    private val privateApp = "test.b"
    private val both = "test.c"
    private val neither = "test.d"
    private val proxyAllow = VpnAppCapture("allow", setOf(proxyApp, both))
    private val rtAllow = PerAppPolicy(PerAppMode.Allow, setOf(privateApp, both))

    @Test
    fun activeSetsMakeOneBuilderUnionAcrossFourModes() {
        val everyoneInScope = setOf(proxyApp, privateApp, both)
        fun policy(proxy: Boolean, rt: Boolean) = HostedAppPolicy(proxyAllow, rtAllow, proxy, rt)
        assertEquals(VpnAppCapture("allow", everyoneInScope), policy(proxy = true, rt = true).capture)
        assertEquals(proxyAllow, policy(proxy = true, rt = false).capture)
        assertEquals(VpnAppCapture("allow", setOf(privateApp, both)), policy(proxy = false, rt = true).capture)
        assertTrue(policy(proxy = false, rt = false).capture.capturesNone)
        assertFalse(policy(proxy = true, rt = true).capture.permits { neither })
    }

    @Test
    fun mixedModesUseEffectiveMembershipAndKeepDirectReadinessSpecific() {
        val mixed = HostedAppPolicy(VpnAppCapture("exclude", setOf(privateApp, neither)), rtAllow, true, true)
        assertEquals(VpnAppCapture("exclude", setOf(neither)), mixed.capture)
        assertTrue(mixed.needsOrdinaryDirect)
        val alreadyCapturedByProxy = HostedAppPolicy(proxyAllow, rtAllow.copy(packages = setOf(both)), true, true)
        assertEquals(proxyAllow, alreadyCapturedByProxy.capture)
        assertFalse(alreadyCapturedByProxy.needsOrdinaryDirect)

        val excludes = HostedAppPolicy(
            VpnAppCapture("exclude", setOf(privateApp, neither)),
            PerAppPolicy(PerAppMode.Exclude, setOf(proxyApp, neither)),
            true, true,
        )
        assertEquals(mixed.capture, excludes.capture)
        assertFalse(excludes.proxy!!.permits { null })
        assertFalse(excludes.rustTier!!.permits { null })
    }

    @Test
    fun twoEgressesNeverTrustTheBuilderUnionAsPermission() {
        val policy = HostedAppPolicy(proxyAllow, rtAllow, true, true)
        fun egress(app: String?, managed: Boolean) = hostedPacketEgress(managed, proxy = true,
            allowProxy = { policy.proxy!!.permits { app } },
            allowManaged = { policy.rustTier!!.permits { app } },
        )
        assertEquals(HostedPacketEgress.Proxy, egress(proxyApp, false))
        assertEquals(HostedPacketEgress.Discard, egress(proxyApp, true))
        assertEquals(HostedPacketEgress.Discard, egress(privateApp, false))
        assertEquals(HostedPacketEgress.RustTier, egress(privateApp, true))
        assertEquals(HostedPacketEgress.Proxy, egress(both, false))
        assertEquals(HostedPacketEgress.RustTier, egress(both, true))
        for (unassigned in listOf(neither, null)) {
            assertEquals(HostedPacketEgress.Discard, egress(unassigned, true))
            assertEquals(HostedPacketEgress.Discard, egress(unassigned, false))
        }
    }

    @Test
    fun defaultAllPolicyDoesNotInheritProxyAllowlist() {
        val all = HostedAppPolicy(proxyAllow, PerAppPolicy(), proxyEnabled = false, rustTierEnabled = true)
        assertEquals(VpnAppCapture("all"), all.rustTier)
        assertEquals(VpnAppCapture("all"), all.capture)
        assertEquals(VpnAppCapture("all"), VpnAppCapture.normalised("exclude", emptySet()))
        assertNotEquals(appPolicyFingerprint("all", emptySet()), appPolicyFingerprint("allow", setOf(proxyApp)))
    }

    @Test
    fun currentHostedContractRejectsDnsBearingRoutesEvenWithAnOtherwiseValidPlan() {
        val address = listOf("172.28.5.1/24")
        val route = listOf("172.28.6.0/24")
        checkNotNull(HostedRoutePlan.parse(1400, address, route, dnsRequested = false))
        assertNull(HostedRoutePlan.parse(1400, address, route, dnsRequested = true))
    }

    @Test
    fun companionToggleKeepsInstalledRulesUntilThatChannelIsReconnected() {
        val installed = HostedAppPolicy(proxyAllow, rtAllow, proxyEnabled = true, rustTierEnabled = true)
        val excludePolicy = PerAppPolicy(PerAppMode.Exclude, setOf(neither))
        val rtOnly = HostedAppPolicy.forTransition(
            VpnAppCapture.None, false, true, null, installed,
        ) { error("The live RT channel must not read its pending rule") }
        assertEquals(installed.rustTier, rtOnly.capture)
        assertNull(rtOnly.proxy)

        val proxyOnly = HostedAppPolicy.forTransition(
            VpnAppCapture.None, true, false, installed, null,
        ) { error("A disabled RT channel must not read rules") }
        assertEquals(proxyAllow, proxyOnly.capture)
        assertNull(proxyOnly.rustTier)

        val rtReconnected = HostedAppPolicy.forTransition(proxyAllow, true, true, proxyOnly, null) { excludePolicy }
        assertEquals(VpnAppCapture("exclude", setOf(neither)), rtReconnected.rustTier)
        assertEquals(VpnAppCapture("exclude", setOf(neither)), rtReconnected.capture)
    }

    @Test
    fun emptyEffectiveAllowAfterPackageRemovalRemainsDistinctFromAll() {
        val saved = HostedAppPolicy(proxyAllow, rtAllow, proxyEnabled = false, rustTierEnabled = true)
        val missing = HostedAppInventory(packageIdentity = { null }, packagesForUid = { null })
        val resolved = hostedInventoryCapture(saved.proxy, saved.rustTier, missing)
        assertTrue(resolved.platform.capturesNone)
        assertFalse(resolved.rustTier!!.permits { error("empty allow needs no owner") })
        assertEquals("rusttier_app_rules_empty", resolved.emptyScope()?.code)
    }
}
