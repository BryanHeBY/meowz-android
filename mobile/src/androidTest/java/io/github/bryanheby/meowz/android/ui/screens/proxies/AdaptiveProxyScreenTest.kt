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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.AdaptiveGroupStatus
import io.github.bryanheby.meowz.android.api.AdaptiveMember
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AdaptiveProxyScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun refreshFailureOnlyAdvertisesGroupsWhenTheyAreVisible() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val group = ProxyGroupUi("Fallback", "LoadBalance", "", emptyList(), adaptive = AdaptiveGroupStatus(emptyList()))
        var state by mutableStateOf(ProxyGroupsUiState(
            state = ServiceState.Connected,
            groups = listOf(group),
            status = ControllerStatus.Stale,
        ))
        compose.setContent {
            MeowzAndroidTheme(darkTheme = false) {
                ProxyGroupsScreen(
                    state = state,
                    contentPadding = PaddingValues(0.dp),
                    onToggleExpanded = {},
                    onSelectNode = { _, _ -> },
                    onTestGroup = {},
                    onRetry = { state = state.copy(status = ControllerStatus.Ready) },
                    onOpenNode = { _, _, _ -> },
                )
            }
        }
        val list = compose.onNodeWithTag("proxy_groups_root")
        val stale = app.getString(R.string.proxy_groups_refresh_stale)
        compose.onNodeWithText(stale).assertIsDisplayed()
        list.performScrollToNode(hasText(group.name))
        compose.onNodeWithText(group.name).assertIsDisplayed()
        list.performScrollToNode(hasText(stale))

        compose.runOnIdle { state = state.copy(groups = emptyList()) }
        compose.onNodeWithText(app.getString(R.string.proxy_groups_refresh_failed)).assertIsDisplayed()
        compose.onNodeWithText(stale).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.proxy_groups_retry)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.proxy_no_groups)).assertIsDisplayed()
    }

    @Test fun latencyIsImmediateAndOnlyThroughputOpensOptions() {
        val group = ProxyGroupUi(
            name = "Los Angeles adaptive proxy group with a long name",
            type = "LoadBalance",
            now = "",
            nodes = listOf(
                ProxyNodeUi("hy", "Direct", NodeDelay.Untested, false, udpSupported = true),
                ProxyNodeUi("nb", "Direct", NodeDelay.Measured(2470), false, udpSupported = true),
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
        var detail by mutableStateOf<String?>(null)
        var results by mutableStateOf<Map<AdaptiveProbeStep, AdaptiveProbeState>>(emptyMap())
        var state by mutableStateOf(ProxyGroupsUiState(
            state = ServiceState.Connected,
            groups = listOf(group),
            expandedGroup = null,
            status = ControllerStatus.Ready,
        ))
        compose.setContent {
            MeowzAndroidTheme(darkTheme = false) {
                Surface {
                    val memberDetail = detail
                    if (memberDetail != null) {
                        ProxyDetailScreen(
                            state = ProxyDetailUiState(name = memberDetail),
                            contentPadding = PaddingValues(14.dp),
                            onTest = {},
                            onRetryDescription = {},
                            adaptiveAction = {
                                AdaptiveMemberProbeAction(
                                    memberDetail, true, false, false, emptyMap(), false,
                                    onDismissResult = {}, onCancel = {},
                                    onConfirm = { down, up, apply ->
                                        assertTrue(down && up && apply)
                                        starts++
                                    },
                                )
                            },
                        )
                    } else ProxyGroupsScreen(
                        state, PaddingValues(14.dp), { groupName ->
                            state = state.copy(expandedGroup = groupName.takeUnless { it == state.expandedGroup })
                        },
                        { _, _ -> error("adaptive selection attempted") },
                        onTestGroup = { latency = it },
                        onRetry = {},
                        onOpenNode = { node, _, adaptive ->
                            assertEquals(group.name, adaptive)
                            detail = node
                        },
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

        val latencyButton = compose.onNodeWithTag("adaptive_group_latency").assertIsDisplayed()
        val speedButton = compose.onNodeWithTag("adaptive_group_probe").assertIsDisplayed()
        val actionRow = compose.onNodeWithTag("adaptive_group_actions").fetchSemanticsNode().boundsInRoot
        val latencyBounds = latencyButton.fetchSemanticsNode().boundsInRoot
        val speedBounds = speedButton.fetchSemanticsNode().boundsInRoot
        assertTrue(latencyBounds.width >= 48f && speedBounds.width >= 48f)
        assertTrue(latencyBounds.right <= speedBounds.left)
        assertTrue(actionRow.contains(latencyBounds.center) && actionRow.contains(speedBounds.center))
        compose.onNodeWithText("2470 ms").assertDoesNotExist()
        compose.onAllNodesWithTag("adaptive_member_latency").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        compose.onAllNodesWithTag("adaptive_member_probe").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        screenshot("adaptive-android-stationary.png")
        latencyButton.performClick()
        compose.runOnIdle { assertEquals(group.name, latency) }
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
        // Opening the deep test expands the group and dismissal keeps it open.
        compose.onNodeWithText("2470 ms").assertIsDisplayed()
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
        compose.onNodeWithTag("proxy_node_nb").performClick()
        compose.onNodeWithTag("proxy_detail_root").assertIsDisplayed()
        screenshot("adaptive-android-node-detail.png")
        compose.onNodeWithTag("adaptive_member_deep_test").performClick()
        compose.onNodeWithTag("adaptive_probe_apply", useUnmergedTree = true).assertIsOn()
        screenshot("adaptive-android-node-deep-test.png")
        compose.onNodeWithTag("adaptive_probe_start").performClick()
        compose.runOnIdle { assertEquals(2, starts) }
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
