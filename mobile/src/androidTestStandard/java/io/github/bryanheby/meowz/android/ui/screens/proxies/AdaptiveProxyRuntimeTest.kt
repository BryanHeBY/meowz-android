package io.github.bryanheby.meowz.android.ui.screens.proxies

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.MainActivity
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.vpn.ServiceState
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AdaptiveProxyRuntimeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun realTabMeasuresLoopbackAndOpensMemberDetailsWithoutSelectingIt() {
        val stopped = {
            val snapshot = AppGraph.runtime.lifecycle.value
            snapshot.session == null && snapshot.state in listOf(ServiceState.Stopped, ServiceState.Idle)
        }
        val context = compose.activity.applicationContext
        assertNull("Requires test VPN consent", android.net.VpnService.prepare(context))
        val previous = runBlocking { AppGraph.profiles.getSelected() }
        if (!stopped()) runBlocking { check(AppGraph.runtime.disconnect(context) == null) }
        compose.waitUntil(12_000, stopped)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { listener ->
            val handled = AtomicInteger()
            val server = thread(isDaemon = true, name = "proxy-latency-fixture") {
                while (!listener.isClosed) {
                    try {
                        listener.accept().use { socket ->
                            socket.soTimeout = 3000
                            val input = socket.getInputStream().bufferedReader()
                            while (!input.readLine().isNullOrEmpty()) Unit
                            Thread.sleep(25)
                            handled.incrementAndGet()
                            socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                    } catch (e: SocketException) {
                        if (!listener.isClosed) throw e
                    }
                }
            }
            val group = "Los Angeles adaptive proxy group with a long name"
            val probeUrl = "http://127.0.0.1:${listener.localPort}/latency"
            val profile = runBlocking {
                AppGraph.profiles.addLocal("Local adaptive QA", """
                    proxies:
                      - {name: lab-a, type: direct}
                      - {name: lab-b, type: direct}
                    proxy-groups:
                      - name: "$group"
                        type: load-balance
                        strategy: adaptive
                        proxies: [lab-a, lab-b]
                        url: $probeUrl
                        interval: 0
                      - {name: Manual selector, type: select, proxies: [lab-a, lab-b]}
                      - {name: Extra loopback group A, type: select, proxies: [lab-a]}
                      - {name: Extra loopback group B, type: select, proxies: [lab-a]}
                      - {name: Extra loopback group C, type: select, proxies: [lab-a]}
                      - {name: Extra loopback group D, type: select, proxies: [lab-a]}
                    rules: ["MATCH,DIRECT"]
                """.trimIndent()).also { AppGraph.profiles.select(it.id) }
            }
            try {
                compose.waitUntil(8_000) {
                    compose.onAllNodes(hasTestTag("vpn_switch") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("vpn_switch").performClick()
                compose.waitUntil(45_000) {
                    AppGraph.runtime.lifecycle.value.session?.profileId == profile.id
                }
                val session = requireNotNull(AppGraph.runtime.lifecycle.value.session)
                val api = MeowzAndroidApi.SessionFactory().forSession(session)
                assertEquals(probeUrl, runBlocking { api.proxies().groups[group]?.testUrl })
                compose.onNodeWithTag("tab_proxy_groups").performClick()
                appear(group)
                compose.onNodeWithTag("adaptive_group_probe").performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithTag("adaptive_probe_close").performClick()
                val startCount = handled.get()
                compose.onNodeWithTag("adaptive_group_latency").performScrollTo().assertIsDisplayed().performClick()
                compose.waitUntil(15_000) { handled.get() >= startCount + 2 }
                compose.waitUntil(7_000) {
                    runBlocking {
                        val session = AppGraph.runtime.lifecycle.value.session ?: return@runBlocking false
                        val api = MeowzAndroidApi.SessionFactory().forSession(session)
                        val proxies = api.proxies()
                        listOf("lab-a", "lab-b").all { name ->
                            (proxies.proxies[name]?.history?.lastOrNull()?.delay ?: 0) > 0
                        }
                    }
                }
                capture("adaptive-real-group.png")
                // Deep test already expanded the group. Another header tap would
                // collapse it and hide the member we are about to inspect.
                compose.onNodeWithTag("proxy_node_lab-a").performScrollTo().assertIsDisplayed().performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("adaptive_member_deep_test") and isEnabled())
                        .fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("adaptive_member_deep_test").performScrollTo().assertIsEnabled().assertIsDisplayed()
                capture("adaptive-real-member.png")
                compose.onNodeWithTag("adaptive_member_deep_test").performClick()
                compose.onNodeWithTag("adaptive_probe_apply", useUnmergedTree = true).assertIsOn()
                capture("adaptive-real-member-dialog.png")
                compose.onNodeWithTag("adaptive_probe_close").performClick()
                compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                appear(group)
                compose.onNodeWithTag("proxy_groups_root").performScrollToNode(hasText("Manual selector"))
                compose.onNodeWithText("Manual selector").performScrollTo().assertIsDisplayed().performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("proxy_node_lab-b").fetchSemanticsNodes().size == 1
                }
                compose.onNodeWithTag("proxy_node_lab-b").performScrollTo().performClick()
                compose.waitUntil(8_000) {
                    runBlocking {
                        val session = AppGraph.runtime.lifecycle.value.session ?: return@runBlocking false
                        MeowzAndroidApi.SessionFactory().forSession(session).proxies().groups["Manual selector"]?.now == "lab-b"
                    }
                }
                assertTrue(handled.get() >= 2)
                compose.onNodeWithTag("proxy_groups_root").performScrollToNode(hasText("Extra loopback group D"))
                capture("adaptive-real-scrolled.png")
            } finally {
                runBlocking { check(AppGraph.runtime.disconnect(context) == null) }
                val vpnStopped = runCatching { compose.waitUntil(30_000, stopped) }.isSuccess
                if (vpnStopped) runBlocking {
                    AppGraph.profiles.delete(profile.id)
                    previous?.let { AppGraph.profiles.select(it.id) }
                }
                listener.close()
                server.join(4_000)
            }
        }
    }

    private fun appear(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = instrumentation.targetContext.filesDir.resolve("adaptive-screenshots").apply { mkdirs() }
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        directory.resolve(name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
