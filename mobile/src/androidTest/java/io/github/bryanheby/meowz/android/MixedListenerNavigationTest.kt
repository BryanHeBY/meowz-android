package io.github.bryanheby.meowz.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import org.junit.Assert.assertTrue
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

        // The stock KSU CI explicitly uses ksuFixture=missing. The override
        // store is daemon-backed, so an unavailable daemon cannot provide a
        // real configuration form. Exercise that failure explicitly instead
        // of waiting for a form that should never be fabricated.
        val missingKsu = BuildConfig.KSU_DAEMON &&
            InstrumentationRegistry.getArguments().getString("ksuFixture") == "missing"
        if (missingKsu) {
            val control = requireNotNull(AppGraph.backend.ksuControl)
            compose.onNodeWithTag("ksu_test_connection").performScrollTo().performClick()
            compose.waitUntil(15_000) {
                control.snapshot.value.connectionStatus is KsuConnectionStatus.SocketMissing
            }
            assertTrue(control.snapshot.value.connectionStatus is KsuConnectionStatus.SocketMissing)
        }

        compose.onNodeWithTag("configuration_override").performScrollTo().performClick()
        compose.onNodeWithTag("configuration_override_form").assertIsDisplayed()
        if (missingKsu) {
            val failure = compose.activity.getString(R.string.override_failed)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("mixed_listener_settings").assertDoesNotExist()
        } else {
            // Standard/Lite and a connected KSU fixture must expose the
            // actual editor on the direct page, with no advanced subpage.
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("mixed_listener_settings").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("mixed_listener_settings").performScrollTo().assertIsDisplayed()
        }
    }
}
