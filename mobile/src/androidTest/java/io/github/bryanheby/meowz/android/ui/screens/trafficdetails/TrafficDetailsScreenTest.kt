package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.traffic.TrafficRow
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** Shared by Standard and KSU. Only the ledger read is synthetic. */
class TrafficDetailsScreenTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = 1_800_000_000_000L
    private val host = TrafficRow("ledger.example", upload = 30, download = 70, requests = 2, lastSeen = now - 3000)
    private var opened: Pair<TrafficGroup, TrafficRow>? = null
    private var requested: TrafficOrder? = null

    private fun showHosts(legacy: Boolean = false) {
        val filter = TrafficFilter(app = "example.client")
        compose.setContent {
            val model = viewModel {
                TrafficDetailsViewModel(
                    filter = filter,
                    period = TrafficPeriod.Today,
                    by = TrafficGroup.Host,
                    read = { _, _, _, _, order, limit, offset ->
                        requested = order
                        val row = if (legacy) host.copy(lastSeen = null) else host
                        val report = TrafficReport(upload = 30, download = 70, requests = 2, rows = listOf(row))
                        if (legacy) report.ordered(order, limit, offset)
                        else report.copy(sort = order.sort.wire, order = order.direction, totalRows = 1)
                    },
                    clearLedger = { error("Unexpected clear") },
                    clock = { now },
                )
            }
            val state by model.uiState.collectAsState()
            MeowzAndroidTheme(darkTheme = false) {
                Surface {
                    TrafficDetailsScreen(
                        state = state,
                        appIcon = { null },
                        contentPadding = PaddingValues(0.dp),
                        onPeriodChange = model::onPeriodChange,
                        onGroupChange = model::onGroupChange,
                        onOrderChange = model::onOrderChange,
                        onPageChange = { model.onPageChange(state, it) },
                        onOpen = { group, row ->
                            if (model.canOpen(group, row, state)) opened = group to row
                        },
                        filter = filter,
                        opened = TrafficGroup.App,
                    )
                }
            }
        }
        compose.onNodeWithTag("traffic_details").performScrollToNode(hasTestTag("traffic_sort"))
    }

    @Test fun appHostsStartWithLatestAndAllFourChoicesReverseTheActualQuery() {
        showHosts()
        val picker = compose.onNodeWithTag("traffic_sort")
        picker.assertTextEquals(context.getString(R.string.traffic_sort_latest))
        compose.runOnIdle { assertEquals(TrafficOrder(TrafficSort.LastSeen), requested) }
        for (sort in listOf(TrafficSort.Bytes, TrafficSort.Name, TrafficSort.Requests, TrafficSort.LastSeen)) {
            val expected = TrafficOrder(sort, ascending = sort == TrafficSort.Name)
            picker.performClick()
            compose.onNodeWithTag("traffic_sort_${sort.name}").performClick()
            compose.runOnIdle { assertEquals(expected, requested) }
            compose.onNodeWithTag("traffic_sort_reverse").performClick()
            compose.runOnIdle { assertEquals(expected.copy(ascending = !expected.ascending), requested) }
        }
        picker.assertTextEquals(context.getString(R.string.traffic_sort_oldest)).performClick()
        compose.onNodeWithTag("traffic_sort_LastSeen").assertIsSelected()
    }

    @Test fun legacyHostShowsUnknownAndDisablesUnsupportedTimeOrdering() {
        showHosts(legacy = true)
        compose.onNodeWithText(context.getString(R.string.traffic_sort_legacy)).assertExists()
        compose.onNodeWithTag("traffic_sort")
            .assertTextEquals(context.getString(R.string.traffic_sort_bytes_high)).performClick()
        compose.onNodeWithTag("traffic_sort_LastSeen").assertIsNotEnabled()
        compose.onNodeWithTag("traffic_sort_Bytes").assertIsSelected().performClick()
        compose.onNodeWithTag("traffic_details").performScrollToNode(hasText(host.name))
        compose.onNode(hasText(host.name) and hasText(context.getString(R.string.traffic_details_unknown)))
            .assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(TrafficGroup.Host to host.copy(lastSeen = null), opened) }
    }

    @Test fun timestampOpensExactLocalTimeAndOnlyRowClickDrillsDown() {
        showHosts()
        compose.onNodeWithTag("traffic_details").performScrollToNode(hasText(host.name))
        compose.onNodeWithText(context.getString(R.string.traffic_just_now)).performClick()
        val expected = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS XXX")
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(now - 3000))
        compose.onNodeWithText("${host.name}\n$expected").assertIsDisplayed()
        compose.runOnIdle { assertNull(opened) }
        compose.onNodeWithText(context.getString(R.string.common_close)).performClick()
        compose.onNodeWithText(host.name).performClick()
        compose.runOnIdle { assertEquals(TrafficGroup.Host to host, opened) }
    }
}
