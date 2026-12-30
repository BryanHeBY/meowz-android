package io.github.bryanheby.meowz.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test

/** The direct settings entry is shared by Standard, Lite and KSU flavors. */
class MixedListenerNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun listenerControlsAreOnTheDirectConfigurationOverridePage() {
        compose.onNodeWithTag("tab_home").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.advanced_listeners))
            .assertDoesNotExist()
        compose.onNodeWithTag("tab_settings").performClick()
        compose.onNodeWithTag("configuration_override").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("mixed_listener_settings").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("mixed_listener_settings").performScrollTo().assertIsDisplayed()
        // No separate advanced subpage or Home shortcut is needed.
        compose.onNodeWithTag("configuration_override_form").assertIsDisplayed()
    }
}
