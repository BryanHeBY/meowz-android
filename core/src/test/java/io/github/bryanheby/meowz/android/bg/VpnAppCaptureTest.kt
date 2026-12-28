package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.repo.PerAppMode
import org.junit.Assert.assertEquals
import org.junit.Test

class VpnAppCaptureTest {
    private fun VpnAppCapture.captures(pkg: String): Boolean = when (mode) {
        "allow" -> pkg in packages
        "exclude" -> pkg !in packages
        else -> true
    }

    @Test
    fun androidCaptureEqualsTheUnionOfBothChannels() {
        val filters = listOf(
            VpnAppCapture("all"),
            VpnAppCapture("allow"),
            VpnAppCapture("exclude"),
            VpnAppCapture("allow", setOf("a", "both")),
            VpnAppCapture("exclude", setOf("b", "both")),
            VpnAppCapture("allow", setOf("b")),
        )
        for (clash in filters) for (zeroTier in filters) {
            for (pkg in listOf("a", "b", "both", "other")) {
                assertEquals(
                    clash.captures(pkg) || zeroTier.captures(pkg),
                    clash.union(zeroTier).captures(pkg),
                )
            }
        }
    }

    @Test
    fun portalBypassIsOptInAndRespectsExplicitAllowLists() {
        val portal = "com.android.captiveportallogin"
        val all = VpnAppCapture("all")
        assertEquals(all, all.withPortalLoginBypass(false) { error("Off must not query packages") })
        assertEquals(all, all.withPortalLoginBypass(true) { emptySet() })
        assertEquals(VpnAppCapture("exclude", setOf(portal)), all.withPortalLoginBypass(true) { setOf(portal) })

        val allowed = VpnAppCapture("allow", setOf(portal, "org.example.browser"))
        assertEquals(allowed, allowed.withPortalLoginBypass(true) { error("Explicit allowlist must win") })
        val excluded = VpnAppCapture("exclude", setOf("org.example.direct"))
        assertEquals(VpnAppCapture("exclude", excluded.packages + portal),
            excluded.withPortalLoginBypass(true) { setOf(portal) })
    }

    @Test
    fun legacyEmptyClashListStillMeansAllApps() {
        for (mode in PerAppMode.entries) {
            assertEquals(VpnAppCapture("all"), VpnAppCapture.fromClash(mode, emptySet()))
        }
    }
}
