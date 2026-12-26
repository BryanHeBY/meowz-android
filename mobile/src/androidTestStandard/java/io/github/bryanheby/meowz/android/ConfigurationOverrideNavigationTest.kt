package io.github.bryanheby.meowz.android

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsProperties
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.ConfigurationOverrideStore
import io.github.bryanheby.meowz.android.preference.DnsSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ConfigurationOverrideNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun advancedRoutingExposesTheSharedNextStartSetting() {
        compose.onNodeWithTag("tab_settings").performClick()
        openGlobalOverride()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("open_advanced_override").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("open_advanced_override").performScrollTo().performClick()
        compose.onNodeWithTag("advanced_override_routing").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("advanced_route_mode_inherit").fetchSemanticsNodes().isNotEmpty()
        }
        for (mode in listOf("inherit", "rule", "global", "direct")) {
            compose.onNodeWithTag("advanced_route_mode_$mode").assertIsEnabled()
        }
    }

    @Test
    fun globalDnsInterceptionIsFirstAndKeepsDetailsBehindHelp() {
        compose.onNodeWithTag("tab_settings").performClick()
        openGlobalOverride()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("override_dns_hijack_heading").fetchSemanticsNodes().isNotEmpty()
        }

        val heading = compose.onNodeWithTag("override_dns_hijack_heading", useUnmergedTree = true)
        val ipv6 = compose.onNodeWithTag("override_ipv6_force_on")
        val headingY = heading.fetchSemanticsNode().positionInRoot.y
        assertTrue(headingY < ipv6.fetchSemanticsNode().positionInRoot.y)
        assertTrue(headingY < compose.onNodeWithTag("dns_mode").fetchSemanticsNode().positionInRoot.y)

        compose.onNodeWithTag("override_dns_hijack_detail").assertDoesNotExist()
        compose.onNodeWithTag("override_dns_hijack_help").performScrollTo().performClick()
        compose.onNodeWithTag("override_dns_hijack_detail").assertExists()
        compose.onNodeWithTag("override_dns_hijack_help_close").performClick()
        compose.onNodeWithTag("override_dns_hijack_detail").assertDoesNotExist()

        for (tag in listOf("default", "on", "off")) {
            compose.onNodeWithTag("override_dns_hijack_$tag").assertDoesNotExist()
        }
        val interception = compose.onNodeWithTag("override_dns_hijack_switch").performScrollTo()
        interception.assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("save_configuration_override").assertIsEnabled()
        compose.onNodeWithTag("save_dns").assertIsNotEnabled()
        interception.performClick().assertIsOn()
    }

    @Test
    fun globalDnsInterceptionSavePersistsOffWithoutChangingResolverSettings() {
        val overrides = ConfigurationOverrideStore.default
        val original = overrides.load()
        val resolverBefore = DnsSettingsStore.default.load()
        try {
            // Fixture runs only on a disposable instrumentation emulator.
            // Explicitly seed the missing setting; test ordering cannot select it.
            overrides.save(null, ConfigurationOverride())
            compose.onNodeWithTag("tab_settings").performClick()
            openGlobalOverride()
            compose.onNodeWithTag("override_dns_hijack_switch")
                .performScrollTo().assertIsOn().performClick().assertIsOff()
            compose.onNodeWithTag("save_dns").assertIsNotEnabled()
            compose.onNodeWithTag("save_configuration_override")
                .performScrollTo().assertIsEnabled().performClick()
            val savedMessage = compose.activity.getString(R.string.override_saved)
            compose.waitUntil(timeoutMillis = 5_000) {
                overrides.load().dnsHijacking == false &&
                    compose.onAllNodesWithText(savedMessage).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(resolverBefore, DnsSettingsStore.default.load())

            compose.activityRule.scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
            }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag("configuration_override").fetchSemanticsNodes().isNotEmpty()
            }
            openGlobalOverride()
            compose.onNodeWithTag("override_dns_hijack_switch").performScrollTo().assertIsOff()
            compose.onNodeWithTag("save_configuration_override").assertIsNotEnabled()
            compose.onNodeWithTag("save_dns").assertIsNotEnabled()
            assertEquals(resolverBefore, DnsSettingsStore.default.load())
        } finally {
            overrides.save(null, original)
        }
    }

    private fun openGlobalOverride() {
        val row = compose.onNodeWithTag("configuration_override").performScrollTo().assertIsDisplayed()
        val rowBounds = row.fetchSemanticsNode().boundsInRoot
        val tabBounds = compose.onNodeWithTag("tab_settings").fetchSemanticsNode().boundsInRoot
        assertTrue("Settings row $rowBounds obscured by bottom bar $tabBounds", rowBounds.bottom <= tabBounds.top)
        row.performClick()
        // Check navigation separately from loading the stored configuration.
        compose.onNodeWithTag("configuration_override_form").assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("override_dns_hijack_switch").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun settingsNetworkOpensTheGlobalFormWithAnUnsavedDraft() {
        compose.onNodeWithTag("tab_settings").performClick()
        compose.onNodeWithTag("dns_mode").assertDoesNotExist()
        openGlobalOverride()

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("save_configuration_override").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("save_configuration_override").assertIsNotEnabled()
        compose.onNodeWithTag("dns_mode").assertExists()
        val forceOn = compose.onNodeWithTag("override_ipv6_force_on")
        val forceOff = compose.onNodeWithTag("override_ipv6_force_off")
        val checked = forceOn.fetchSemanticsNode().config[SemanticsProperties.Selected]
        (if (checked) forceOff else forceOn).performScrollTo().performClick()
        val save = compose.onNodeWithTag("save_configuration_override")
        save.assertIsEnabled()
        compose.onNodeWithTag("save_dns").assertIsNotEnabled()
    }
}
