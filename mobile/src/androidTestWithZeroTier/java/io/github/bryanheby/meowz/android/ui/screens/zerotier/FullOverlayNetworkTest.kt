package io.github.bryanheby.meowz.android.ui.screens.zerotier

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.MainActivity
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.repo.OverlaySettingsRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Exercises the shipping Standard Full overlay, distinct from the hosted SDK trial. */
class FullOverlayNetworkTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun existingEntrySavesAppliesCopiesAndRemovesIsolatedNetwork() {
        val store = OverlaySettingsRepository()
        val id = "deadbeef00000001"
        compose.onNodeWithTag("tab_zerotier").performClick()
        compose.waitUntil(8_000) {
            compose.onAllNodes(hasTestTag("zt_add") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("zt_add").assertIsDisplayed()
        compose.onNodeWithTag("tab_zerotier").assertIsDisplayed()
        screenshot("rto-home")
        compose.onNodeWithTag("zt_add").performClick()
        compose.onNodeWithTag("zt_network_id").performTextInput(id)
        compose.onNodeWithText(compose.activity.getString(R.string.zt_network_label)).performTextInput("Isolated lab")
        compose.onNodeWithTag("zt_apply").performClick()
        compose.waitUntil(8_000) { runBlocking { store.load().networkList().singleOrNull()?.id == id } }
        compose.waitUntil(8_000) { compose.onAllNodesWithText("Isolated lab").fetchSemanticsNodes().isNotEmpty() }
        val toggle = compose.onNodeWithTag("rusttier_detail_switch")
        toggle.assertIsOff()
        screenshot("rto-saved-network")
        toggle.performClick()
        // Fresh API 36 userdata can take more than 20 seconds to start :vpn.
        compose.waitUntil(45_000) {
            runBlocking { store.load().enabled && store.load().network == id } &&
                AppGraph.runtime.state.value == ServiceState.Connected
        }
        compose.waitUntil(20_000) { runBlocking { store.runtime()?.network == id } }
        val runtime = runBlocking { requireNotNull(store.runtime()) }
        assertEquals(id, runtime.network)
        assertTrue("Isolated network must not be presented as joined", runtime.phase != "ready")
        toggle.assertIsOn()
        screenshot("rto-switch-on")
        toggle.performClick()
        compose.waitUntil(12_000) {
            runBlocking { !store.load().enabled } &&
                toggle.fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == ToggleableState.Off
        }
        toggle.assertIsOff()
        screenshot("rto-switch-off")

        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithTag("rusttier_tab_diagnostics").performClick()
        compose.onNodeWithTag("rusttier_copy_diagnostics").performScrollTo().performClick()
        compose.runOnIdle {
            val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
            val copied = JSONObject(requireNotNull(clipboard.primaryClip?.getItemAt(0)?.text).toString())
            assertEquals("stopped", copied.getString("status"))
        }
        screenshot("rto-diagnostics")
        compose.onNodeWithTag("rusttier_tab_networks").performClick()
        compose.onNodeWithText("Isolated lab").performClick()
        compose.onNodeWithText("Delete network").performScrollTo().performClick()
        compose.onNodeWithText("Delete", useUnmergedTree = true).performClick()
        compose.waitUntil(8_000) { runBlocking { store.load().networkList().isEmpty() } }
        compose.onNodeWithText("No saved networks").assertIsDisplayed()
    }

    private fun screenshot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("rustTierScreenshots") != "true") return
        val output = compose.activity.filesDir.resolve("rto-screenshots").apply { mkdirs() }
        checkNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
            output.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
