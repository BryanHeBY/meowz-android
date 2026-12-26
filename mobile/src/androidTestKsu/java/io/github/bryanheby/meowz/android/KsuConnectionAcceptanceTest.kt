package io.github.bryanheby.meowz.android

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.vpn.ServiceState
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Run against a preconfigured private fixture. Never starts, stops or reconfigures the daemon. */
class KsuConnectionAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun settingsChecksTheRealSocketAndSeparatesDaemonFromEngine() {
        val fixture = InstrumentationRegistry.getArguments().getString("ksuFixture")
        assumeTrue("Requires ksuFixture=stopped or missing", fixture in setOf("stopped", "missing"))
        val control = requireNotNull(AppGraph.backend.ksuControl)
        compose.onNodeWithTag("tab_settings").performClick()
        compose.onNodeWithTag("ksu_test_connection").performScrollTo().performClick()
        val success = compose.activity.getString(R.string.ksu_test_connection_ok)
        compose.waitUntil(15_000) {
            if (fixture == "stopped") compose.onAllNodesWithText(success).fetchSemanticsNodes().isNotEmpty()
            else control.snapshot.value.connectionStatus is KsuConnectionStatus.SocketMissing
        }
        val status = control.snapshot.value
        if (fixture == "stopped") {
            assertEquals(KsuConnectionStatus.Connected, status.connectionStatus)
            assertTrue((status.pid ?: 0) > 0)
            assertEquals(ServiceState.Stopped, AppGraph.backend.runtime.state.value)
        } else {
            assertTrue(status.connectionStatus is KsuConnectionStatus.SocketMissing)
            assertTrue(compose.onAllNodesWithText(success).fetchSemanticsNodes().isEmpty())
        }
    }
}
