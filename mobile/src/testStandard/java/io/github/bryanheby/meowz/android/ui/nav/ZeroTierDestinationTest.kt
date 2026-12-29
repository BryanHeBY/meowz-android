package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroTierDestinationTest {
    @Test fun zeroTierIsOnlyATopLevelDestinationInTheFullEdition() {
        val networkTab = TABS.singleOrNull { it.testTag == "tab_zerotier" }
        assertEquals(BuildConfig.ZEROTIER || BuildConfig.RUSTTIER_PRIVATE_TRIAL, networkTab != null)
        if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) assertEquals(RustTierUiDestination, networkTab?.dest)
        if (BuildConfig.APPLICATION_ID.endsWith(".lite")) {
            assertEquals(listOf(Dest.Home, Dest.ProxyGroups, Dest.Utility, Dest.Settings), TABS.map { it.dest })
        }
        assertEquals(TABS.size, TABS.map { it.testTag }.distinct().size)
        assertTrue(TABS.any { it.dest == Dest.Home })
    }
}
