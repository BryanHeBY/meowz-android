package io.github.bryanheby.meowz.android.bg

import org.rusttier.android.perapp.PerAppMode
import org.rusttier.android.perapp.PerAppPolicy
import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedAppInventoryTest {
    private val a = "qa.synthetic.a"
    private val b = "qa.synthetic.b"
    private val c = "qa.synthetic.c"
    private val d = "qa.synthetic.d"
    private val own = "qa.synthetic.vpn"
    private val missing = "qa.synthetic.missing"
    private val all = VpnAppCapture("all")

    private fun allow(vararg names: String) = VpnAppCapture("allow", names.toSet())
    private fun exclude(vararg names: String) = VpnAppCapture("exclude", names.toSet())

    private fun inventory(
        records: Map<String, HostedPackageIdentity> = mapOf(
            a to HostedPackageIdentity(10001, null),
            b to HostedPackageIdentity(10002, "group"),
            c to HostedPackageIdentity(10002, "group"),
            d to HostedPackageIdentity(10004, null),
            own to HostedPackageIdentity(10005, null),
        ),
        user: Int = 10,
        packages: (Int) -> Set<String>? = { uid -> records.filterValues { it.uid == uid }.keys },
        missingReason: (String) -> HostedAppCaptureIssue = { HostedAppCaptureIssue.MissingOrInvisible },
        visibleInstalledPackages: () -> Map<String, Int> = { records.mapValues { it.value.uid } },
    ) = HostedAppInventory(records::get, packages, excludedPackages = setOf(own), missingReason = missingReason,
        visibleInstalledPackages = visibleInstalledPackages, userUid = user)

    @Test fun directLaneRequirementMatchesEffectiveProxyAndRustTierScopes() {
        // An old saved proxy allowlist must not affect a standalone RT start.
        val rt = VpnAppCapture.fromPerAppPolicy(PerAppPolicy())
        val alone = hostedInventoryCapture(null, rt, inventory())
        assertFalse(alone.needsOrdinaryDirect)
        assertEquals(all, alone.rustTier)
        assertNull(alone.emptyScope())

        val normal = hostedInventoryCapture(all, rt, inventory())
        assertFalse(normal.needsOrdinaryDirect)
        assertEquals(all, normal.proxy)
        assertNull(normal.emptyScope())

        val restricted = allow(a)
        val proxyOnly = hostedInventoryCapture(restricted, null, inventory())
        val rtOnly = hostedInventoryCapture(null, restricted, inventory())
        assertFalse(proxyOnly.needsOrdinaryDirect)
        assertFalse(rtOnly.needsOrdinaryDirect)
        assertEquals(restricted, proxyOnly.platform)
        assertEquals(restricted, rtOnly.platform)
        assertNull(proxyOnly.emptyScope())
        assertNull(rtOnly.emptyScope())
        val mixed = hostedInventoryCapture(restricted, rt, inventory())
        assertTrue(mixed.needsOrdinaryDirect)
        assertEquals(restricted, mixed.proxy)
        assertEquals(all, mixed.rustTier)
        assertEquals(all, mixed.platform)
        assertNull(mixed.emptyScope())

        val same = hostedInventoryCapture(restricted, restricted, inventory())
        assertFalse(same.needsOrdinaryDirect)
        assertEquals(restricted, same.platform)

        val explicitExclusion = hostedInventoryCapture(exclude(a), rt, inventory())
        assertTrue(explicitExclusion.needsOrdinaryDirect)
        assertEquals(exclude(a), explicitExclusion.proxy)
    }

    @Test fun `missing names do not invalidate 54 saved selections or mutate either rule`() {
        val saved = allow(a, d, *Array(52) { "$missing$it" })
        val plan = hostedInventoryCapture(saved, null, inventory())
        assertEquals(54, saved.packages.size)
        assertEquals(allow(a, d), plan.platform)
        assertEquals((0..51).associate { "$missing$it" to HostedAppCaptureIssue.MissingOrInvisible }, plan.proxyIssues)
        assertNull(plan.rustTier)
    }

    @Test fun `reinstall only becomes fully applied after a newly resolved capture plan`() {
        val proxy = allow(a, missing)
        val rt = PerAppPolicy(PerAppMode.Allow, setOf(d, missing))
        val oldPlan = hostedInventoryCapture(proxy, allow(d, missing), inventory())
        assertEquals(allow(a, d), oldPlan.platform)
        assertNull(oldPlan.installedProxyFingerprint(proxy))
        assertNull(oldPlan.installedRustTierFingerprint(rt))

        val afterReinstall = inventory(records = mapOf(
            a to HostedPackageIdentity(10001, null),
            d to HostedPackageIdentity(10004, null),
            missing to HostedPackageIdentity(10009, null),
        ))
        val newPlan = hostedInventoryCapture(proxy, allow(d, missing), afterReinstall)
        assertEquals(allow(a, d, missing), newPlan.platform)
        assertEquals(appPolicyFingerprint("allow", proxy.packages), newPlan.installedProxyFingerprint(proxy))
        assertEquals(appPolicyFingerprint("allow", rt.packages), newPlan.installedRustTierFingerprint(rt))
        assertNull(oldPlan.installedProxyFingerprint(proxy))
        assertNull(oldPlan.installedRustTierFingerprint(rt))
    }

    @Test fun `scope inactive independently and unconfigured default is all`() {
        val plan = hostedInventoryCapture(null, all, inventory(packages = { error("No package lookup") }))
        assertEquals(all, plan.platform)
        assertTrue(plan.proxyIssues.isEmpty())
        assertEquals(HostedAppVote.Deny, plan.proxy.vote(null))
        assertEquals(HostedAppVote.Allow, all.vote(null))
    }

    @Test fun `empty allow remains none even for explicitly unavailable packages`() {
        assertTrue(hostedInventoryCapture(allow(), null, inventory()).platform.capturesNone)
        assertTrue(hostedInventoryCapture(allow(missing), null, inventory()).platform.capturesNone)
        assertEquals(all, hostedInventoryCapture(exclude(), null, inventory()).platform)
        assertEquals(HostedAppVote.Deny, allow().vote(null))
    }

    @Test fun `unanimous shared UID allows exact membership and one platform name`() {
        val inventory = inventory()
        val appGroup = inventory.group(10002)
        assertEquals(setOf(b, c), appGroup?.packages)
        assertEquals(HostedAppVote.Allow, allow(b, c).vote(appGroup))
        assertEquals(HostedAppVote.Deny, exclude(b, c).vote(appGroup))
        assertEquals(HostedAppVote.Deny, allow(a).vote(appGroup))
        assertEquals(allow(b), hostedInventoryCapture(allow(b, c), null, inventory).platform)
        assertEquals(exclude(b), hostedInventoryCapture(exclude(b, c), null, inventory).platform)
    }

    @Test fun `shared UID split cannot widen proxy or impersonate a RustTier only direct vote`() {
        val inventory = inventory()
        val shared = inventory.group(10002)
        val mz = allow(a, b)
        val rt = allow(b, c)
        val plan = hostedInventoryCapture(mz, rt, inventory)
        assertEquals(HostedAppVote.Undecidable, mz.vote(shared))
        assertEquals(HostedAppVote.Allow, rt.vote(shared))
        assertEquals(HostedAppVote.Undecidable, exclude(b).vote(shared))
        assertEquals(allow(a, b), plan.platform)
        assertEquals(allow(a), plan.proxy)
        assertEquals(mapOf(b to HostedAppCaptureIssue.SharedPolicyConflict), plan.proxyIssues)
        assertTrue(plan.rustTierIssues.isEmpty())
    }

    @Test fun `explicit exclusion is not silently removed for a split or unverified named UID`() {
        val proxy = exclude(b)
        val inv = inventory()
        assertEquals(exclude(b), hostedInventoryCapture(proxy, null, inv).platform)
        assertEquals(setOf(b, c), hostedInventoryCapture(proxy, null, inv).proxy?.packages)
        val groupIncomplete = inventory(packages = { setOf(b, c, missing) })
        assertEquals(exclude(b), hostedInventoryCapture(proxy, null, groupIncomplete).platform)
        assertEquals(HostedAppVote.Undecidable, proxy.vote(groupIncomplete.group(10002)))
        assertEquals(HostedAppCaptureIssue.UnverifiedUid, hostedInventoryCapture(proxy, null, groupIncomplete).proxyIssues[b])
    }

    @Test fun `missing name unknown UID inconsistent member and configured service cannot gain scoped access`() {
        val inv = inventory(packages = { setOf(b, d) })
        assertNull(inv.group(-1))
        assertNull(inv.group(10002))
        assertNull(inventory().group(10005))
        assertEquals(HostedAppVote.Undecidable, allow(own).vote(inventory().group(10005)))
        val plan = hostedInventoryCapture(allow(own, a), null, inventory())
        assertFalse(plan.platform.packages.contains(own))
        assertEquals(HostedAppCaptureIssue.SelfSelection, plan.proxyIssues[own])
    }

    @Test fun `UID changing between lookups never validates a different application`() {
        val inv = inventory(packages = { uid -> if (uid == 10001) setOf(d) else emptySet() })
        val plan = hostedInventoryCapture(allow(a), null, inv)
        assertTrue(plan.platform.capturesNone)
        assertEquals(HostedAppCaptureIssue.UnverifiedUid, plan.proxyIssues[a])
    }

    @Test fun `ordinary mixed capture uses the active effective union without a census`() {
        val proxy = exclude(a, d)
        val rt = allow(a)
        val plan = hostedInventoryCapture(proxy, rt, inventory(visibleInstalledPackages = { error("Unexpected census") }))
        assertEquals(exclude(d), plan.platform)
        assertEquals(HostedAppVote.Deny, proxy.vote(inventory().group(10001)))
        assertEquals(HostedAppVote.Allow, rt.vote(inventory().group(10001)))
        assertEquals(HostedAppVote.Undecidable, proxy.vote(null))
    }

    @Test fun `singleton declaring a shared UID does not prove the UID group`() {
        val inventory = inventory(packages = { setOf(b) })
        assertNull(inventory.group(10002))
        assertEquals(allow(), hostedInventoryCapture(allow(b), null, inventory).platform)
        assertEquals(exclude(b), hostedInventoryCapture(exclude(b), null, inventory).platform)
    }

    @Test fun `uninstalled and invisible are distinct only if confirmed by source`() {
        val inventory = inventory(missingReason = { name ->
            if (name == missing) HostedAppCaptureIssue.ConfirmedUninstalled else HostedAppCaptureIssue.MissingOrInvisible
        })
        val plan = hostedInventoryCapture(allow(missing, "$missing-hidden", a), null, inventory)
        assertEquals(HostedAppCaptureIssue.ConfirmedUninstalled, plan.proxyIssues[missing])
        assertEquals(HostedAppCaptureIssue.MissingOrInvisible, plan.proxyIssues["$missing-hidden"])
        assertEquals(allow(a), plan.platform)
    }

    @Test fun `one unavailable proxy exclusion compiles to proven apps and never all`() {
        val inv = inventory(visibleInstalledPackages = { mapOf(a to 10001, b to 10002, c to 10002, d to 10099, missing to 10003) })
        val plan = hostedInventoryCapture(exclude(missing), null, inv)
        assertEquals(allow(a), plan.platform)
        assertEquals(allow(a), plan.proxy)
        assertEquals(HostedAppCaptureIssue.MissingOrInvisible, plan.proxyIssues[missing])
        assertTrue(plan.rustTierIssues.isEmpty())
    }

    @Test fun `unavailable exclusion with no provable apps yields a truly empty allow list`() {
        val plan = hostedInventoryCapture(exclude(missing), null, inventory(visibleInstalledPackages = { emptyMap() }))
        assertTrue(plan.platform.capturesNone)
        assertTrue(plan.proxy?.capturesNone == true)
    }

    @Test fun `mixed policies keep the finite complement confined to the affected scope`() {
        val proxy = exclude(a, missing)
        val rt = allow(a, b, c)
        val plan = hostedInventoryCapture(proxy, rt, inventory())
        assertEquals(allow(d), plan.proxy)
        assertEquals(allow(a, b, c), plan.rustTier)
        assertEquals(allow(a, b, d), plan.platform)
        assertTrue(plan.needsOrdinaryDirect)
    }

    @Test fun `confirmed uninstall retains a finite plan and reinstall stays excluded`() {
        val records = mutableMapOf(a to HostedPackageIdentity(10001, null))
        val inventory = inventory(records, missingReason = { HostedAppCaptureIssue.ConfirmedUninstalled })
        val saved = exclude(missing)
        val before = hostedInventoryCapture(saved, null, inventory)
        assertEquals(allow(a), before.platform)
        assertEquals(HostedAppCaptureIssue.ConfirmedUninstalled, before.proxyIssues[missing])
        records[missing] = HostedPackageIdentity(10003, null)
        assertEquals(HostedAppVote.Deny, before.proxy.vote(inventory.group(10003)))
        val after = hostedInventoryCapture(saved, null, inventory)
        assertEquals(exclude(missing), after.platform)
        assertTrue(after.proxyIssues.isEmpty())
    }

    @Test fun descriptorReuseIncludesTheUserUidBindingsAndPlatformGroupMembership() {
        val policy = allow(a, d)
        fun plan(aUid: Int, visibleD: Boolean, user: Int = 11) = hostedInventoryCapture(
            policy, null, inventory(records = buildMap {
                put(a, HostedPackageIdentity(aUid, null))
                if (visibleD) put(d, HostedPackageIdentity(10004, null))
            }, user = user),
        )
        val initial = plan(10001, false)
        val later = plan(10001, true)
        assertTrue(initial.sameBindings(plan(10001, false)))
        assertFalse(initial.sameBindings(later))
        assertFalse(later.sameBindings(plan(10007, true)))
        assertFalse(later.sameBindings(plan(10001, true, user = 12)))
        val unverified = hostedInventoryCapture(exclude(a), null, inventory(packages = { null }))
        assertFalse(unverified.sameBindings(unverified))
    }
}
