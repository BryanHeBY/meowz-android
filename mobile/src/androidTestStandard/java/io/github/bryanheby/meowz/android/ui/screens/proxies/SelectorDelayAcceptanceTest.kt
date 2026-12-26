package io.github.bryanheby.meowz.android.ui.screens.proxies

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.MainActivity
import io.github.bryanheby.meowz.android.StandardMeowzBackend
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.aidl.ControllerEndpoint
import io.github.bryanheby.meowz.android.aidl.VpnServiceSnapshot
import io.github.bryanheby.meowz.android.vpn.ServiceState
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Real activity, navigation, controller client and ViewModel with an isolated controller. */
class SelectorDelayAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun successfulRowsSurviveTheSelectorTimeoutAndHistoryRefresh() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(Build.HARDWARE == "ranchu" && args.getString("isolatedSelectorFixture") == "true")
        val baseline = args.getString("expectOldMerge") == "true"
        val activity = compose.activity
        val fixture = SelectorController()
        // Feed the production Binder callback adapter. The controller must come from the same
        // state flow used by MainActivity and the real proxy screen.
        val vpn = (AppGraph.backend as StandardMeowzBackend).vpn
        val previous = runBlocking { AppGraph.profiles.getSelected() }
        val profile = runBlocking {
            AppGraph.profiles.addLocal("隔离延迟样本", "mode: rule\nrules: ['MATCH,DIRECT']")
                .also { AppGraph.profiles.select(it.id) }
        }
        MockWebServer().use { server ->
            server.dispatcher = fixture
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            compose.runOnIdle {
                vpn.lifecycleChanged(
                    301, VpnServiceSnapshot(
                        state = ServiceState.Connected.ordinal,
                        runId = "selector-fixture",
                        profileId = profile.id,
                        profileName = profile.name,
                        controller = ControllerEndpoint(server.port, CAPABILITY),
                    ), null,
                )
            }
            try {
                compose.waitUntil(5_000) {
                    AppGraph.runtime.lifecycle.value.session?.let {
                        it.binding == 301L && it.runId == "selector-fixture" && it.profileId == profile.id
                    } == true
                }
                val action = activity.getString(R.string.proxy_url_test_all)
                val testing = activity.getString(R.string.proxy_testing)
                val timeout = activity.getString(R.string.proxy_delay_timeout)
                val failed = activity.getString(R.string.proxy_detail_failed)
                val labels = SAMPLES.values.map { activity.getString(R.string.proxy_delay_ms, it) }
                compose.onNodeWithTag("tab_proxy_groups").performClick()
                waitFor { countText(GROUP) == 1 }
                compose.onNodeWithText(GROUP).performClick()
                compose.onNodeWithContentDescription(action).performClick()
                waitFor { labels.all { countText(it) == 1 } }
                compose.onNodeWithContentDescription(testing).assertExists()
                labels.forEach { compose.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed() }
                screenshot(if (baseline) "before-in-progress.png" else "after-in-progress.png")

                fixture.releaseTimeout.countDown()
                // The selected-member label changes only in the post-test GET,
                // so the assertion cannot race the brief pre-refresh overlay.
                waitFor { countText("Selector · 东京") == 1 }
                compose.onNodeWithContentDescription(action).assertIsDisplayed()
                if (baseline) {
                    labels.forEach { compose.onNodeWithText(it, useUnmergedTree = true).assertDoesNotExist() }
                    assertTrue(countText(timeout) >= 1)
                } else {
                    labels.forEach { compose.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed() }
                    compose.onAllNodesWithText(timeout, useUnmergedTree = true).assertCountEquals(1)
                    compose.onAllNodesWithText(failed, useUnmergedTree = true).assertCountEquals(1)
                }
                screenshot(if (baseline) "before-complete.png" else "after-complete.png")
                assertTrue(fixture.timeoutReported.get())
            } finally {
                fixture.releaseTimeout.countDown()
                compose.runOnIdle { vpn.lifecycleChanged(302, null, null) }
                compose.waitUntil(5_000) { AppGraph.runtime.lifecycle.value.session == null }
                runBlocking {
                    AppGraph.profiles.delete(profile.id)
                    previous?.let { AppGraph.profiles.select(it.id) }
                }
                AppGraph.runtime.refresh()
            }
        }
    }

    private fun countText(label: String) = compose.onAllNodesWithText(label, useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).size

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(12_000, condition)

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val output = File(instrumentation.targetContext.filesDir, "selector-proof").apply { mkdirs() }
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(output, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
    }

    private class SelectorController : Dispatcher() {
        val releaseTimeout = CountDownLatch(1)
        val timeoutReported = AtomicBoolean()

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.getHeader("Authorization") != "Bearer $CAPABILITY") return reply(401)
            val segments = request.requestUrl?.pathSegments.orEmpty()
            if (segments.size == 3 && segments[0] == "proxies" && segments[2] == "delay") {
                val node = segments[1]
                SAMPLES[node]?.let { return reply(200, """{"delay":$it}""") }
                if (node == "洛杉矶 b") return reply(503)
                if (node == "NJU-NUC") {
                    check(releaseTimeout.await(10, TimeUnit.SECONDS))
                    timeoutReported.set(true)
                    return reply(504)
                }
            }
            return when (request.requestUrl?.encodedPath) {
                "/configs" -> reply(200, """{"mode":"rule"}""")
                "/providers/proxies" -> reply(200, """{"providers":{}}""")
                "/proxies" -> reply(200, proxies())
                else -> reply(404)
            }
        }

        private fun proxies(): String {
            val refreshed = timeoutReported.get()
            val selected = if (refreshed) "东京" else "洛杉矶 c"
            val members = NODES.joinToString(",") { "\"$it\"" }
            val history = if (refreshed) ""","history":[{"time":"2026-12-11T08:18:00Z","delay":0}]""" else ""
            val rows = NODES.joinToString(",") { """"$it":{"type":"Socks5"$history}""" }
            return """{"proxies":{"$GROUP":{"type":"Selector","all":[$members],"now":"$selected"},$rows}}"""
        }

        private fun reply(code: Int, content: String = """{"message":"isolated fixture"}""") =
            MockResponse().setResponseCode(code).addHeader("Content-Type", "application/json").setBody(content)
    }

    private companion object {
        const val GROUP = "精细选择"
        val CAPABILITY = "d".repeat(64)
        val SAMPLES = linkedMapOf("洛杉矶 c" to 1135, "洛杉矶 co" to 694, "香港" to 693, "东京" to 1383)
        val NODES = SAMPLES.keys + listOf("洛杉矶 b", "NJU-NUC")
    }
}
