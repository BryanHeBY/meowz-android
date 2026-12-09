package io.github.bryanheby.meowz.android.ui.screens.proxies

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.AdaptiveGroupStatus
import io.github.bryanheby.meowz.android.api.AdaptiveMember
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.bg.BaseService
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AdaptiveProxyScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun latencyIsImmediateAndOnlyThroughputOpensOptions() {
        val group = ProxyGroupUi(
            name = "Adaptive preview",
            type = "LoadBalance",
            now = "",
            nodes = listOf(
                ProxyNodeUi("hy", "Direct", NodeDelay.Untested, false, udpSupported = true),
                ProxyNodeUi("nb", "Direct", NodeDelay.Measured(22), false, udpSupported = true),
                ProxyNodeUi("trojan", "Direct", NodeDelay.Measured(36), false, udpSupported = false),
            ),
            adaptive = AdaptiveGroupStatus(listOf(
                AdaptiveMember("hy", 0.59, 0.15, true, true),
                AdaptiveMember("nb", 0.29, 0.85, true, true),
                AdaptiveMember("trojan", 0.12, 0.0, true, false),
            )),
        )
        var latency = ""
        var starts = 0
        var results by mutableStateOf<Map<AdaptiveProbeStep, AdaptiveProbeState>>(emptyMap())
        var state by mutableStateOf(ProxyGroupsUiState(
            state = BaseService.State.Connected,
            groups = listOf(group),
            expandedGroup = group.name,
            status = ControllerStatus.Ready,
        ))
        compose.setContent {
            MeowzAndroidTheme(darkTheme = false) {
                Surface {
                    ProxyGroupsScreen(
                        state, PaddingValues(14.dp), {}, { _, _ -> error("adaptive selection attempted") },
                        onTestGroup = { latency = it },
                        onTestNode = { _, member -> latency = member },
                        onRetry = {},
                        onOpenNode = { _, _ -> },
                        deepResults = results,
                        onDeepDismiss = { results = emptyMap() },
                        onDeepTest = { _, member, down, up, apply ->
                            assertEquals(true, down && up && apply)
                            starts++
                            state = state.copy(groups = listOf(group.copy(adaptive = AdaptiveGroupStatus(listOf(
                                AdaptiveMember("hy", 0.67, 0.15, true, true),
                                AdaptiveMember("nb", 0.21, 0.85, true, true),
                                AdaptiveMember("trojan", 0.12, 0.0, true, false),
                            )))))
                            results = adaptiveProbePlan(member?.let(::listOf) ?: group.nodes.map { it.name }, down, up)
                                .associateWith { AdaptiveProbeState.Complete(AdaptiveSpeedResult(53.2, apply, 1_048_576)) }
                        },
                    )
                }
            }
        }

        compose.onAllNodesWithTag("adaptive_member_latency")[0].performClick()
        compose.runOnIdle { assertEquals("hy", latency) }
        compose.onNodeWithTag("adaptive_probe_site").assertDoesNotExist()

        compose.onNodeWithTag("adaptive_group_probe").performClick()
        compose.runOnIdle { assertEquals(0, starts) }
        compose.onNodeWithTag("adaptive_probe_site").assertExists()
        compose.onNodeWithTag("adaptive_probe_download", useUnmergedTree = true).assertIsOn()
        compose.onNodeWithTag("adaptive_probe_upload", useUnmergedTree = true).assertIsOn()
        compose.onNodeWithTag("adaptive_probe_apply", useUnmergedTree = true).assertIsOn()
        screenshot("adaptive-android-cloudflare.png")

        compose.onNodeWithTag("adaptive_probe_start").performClick()
        compose.runOnIdle { assertEquals(1, starts) }
        compose.onAllNodesWithTag("adaptive_probe_result")[0].assertExists()
        screenshot("adaptive-android-completed.png")
        // The short-screen dialog keeps all six results scrollable, rather than clipping the last direction.
        val finalResult = compose.onAllNodesWithTag("adaptive_probe_result")[5]
        finalResult.performScrollTo().assertIsDisplayed()
        screenshot("adaptive-android-completed-scrolled.png")
        compose.onNodeWithTag("adaptive_probe_close").performClick()
        compose.onNodeWithTag("adaptive_probe_site").assertDoesNotExist()
        compose.onNodeWithText("TCP 67%").assertExists()
        compose.onNodeWithText("UDP 85%").assertExists()
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithContentDescription("UDP " + app.getString(R.string.proxy_adaptive_unsupported)).assertExists()
        screenshot("adaptive-android-after-close.png")

        compose.onNodeWithTag("adaptive_sort").performClick()
        compose.onNodeWithText(app.getString(R.string.proxy_adaptive_sort_udp)).performClick()
        val highestUdp = compose.onNodeWithText("nb", useUnmergedTree = true).fetchSemanticsNode()
        val lowerUdp = compose.onNodeWithText("hy", useUnmergedTree = true).fetchSemanticsNode()
        org.junit.Assert.assertTrue(highestUdp.positionInRoot.y < lowerUdp.positionInRoot.y)
        compose.onAllNodesWithTag("adaptive_member_probe")[0].performClick()
        compose.onNodeWithTag("adaptive_probe_site").assertExists()
        compose.runOnIdle { assertEquals(1, starts) }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("adaptiveScreenshots") != "true") return
        // Compose semantics are idle before the platform window exit/enter transition finishes.
        SystemClock.sleep(550)
        instrumentation.waitForIdleSync()
        val directory = File(instrumentation.targetContext.filesDir, "adaptive-screenshots").apply { mkdirs() }
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
    }
}
