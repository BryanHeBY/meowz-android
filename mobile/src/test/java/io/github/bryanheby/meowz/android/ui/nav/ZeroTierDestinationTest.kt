package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.BuildConfig
import io.github.bryanheby.meowz.android.core.BuildConfig as CoreBuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroTierDestinationTest {
    @Test fun zeroTierIsOnlyATopLevelDestinationInTheFullEdition() {
        val networkTab = TABS.singleOrNull { it.testTag == "tab_zerotier" }
        assertEquals(BuildConfig.ZEROTIER || CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL, networkTab != null)
        if (CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL) assertEquals(RustTierUiDestination, networkTab?.dest)
        assertEquals(TABS.size, TABS.map { it.testTag }.distinct().size)
        assertTrue(TABS.any { it.dest == Dest.Home })
    }
}
