package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.traffic.TrafficRow
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import io.github.bryanheby.meowz.android.ui.screens.home.TOP_TRAFFIC_ROWS
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficDetailsViewModelTest {

    private data class Read(val from: LocalDate, val to: LocalDate, val by: TrafficGroup, val filter: TrafficFilter)

    /** Every read, in order. */
    private val reads = mutableListOf<Read>()
    private val requested = mutableListOf<TrafficOrder>()
    private val pages = mutableListOf<Pair<Int, Int>>()
    private var supportsLastSeen = true
    private var clears = 0

    /** What every read fails with, while set. */
    private var failure: IOException? = null

    /** The app labels known, and every package asked for. */
    private val labels = MutableStateFlow<Map<String, String>>(emptyMap())
    private val labelRequests = mutableListOf<String>()

    private var today = LocalDate.of(2026, 1, 15)

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun read(from: Long, to: Long, by: TrafficGroup, filter: TrafficFilter, order: TrafficOrder): TrafficReport {
        reads += Read(LocalDate.ofEpochDay(from), LocalDate.ofEpochDay(to), by, filter)
        failure?.let { throw it }
        return TrafficReport(
            sort = order.sort.wire.takeIf { supportsLastSeen },
            order = order.direction.takeIf { supportsLastSeen },
            upload = 1,
            download = 2,
            requests = 3,
            rows = listOf(TrafficRow(name = "${by.name}-${reads.size}", upload = 1, download = 2, requests = 3)),
        )
    }

    private fun TestScope.viewModel(
        filter: TrafficFilter = TrafficFilter(),
        period: TrafficPeriod = TrafficPeriod.Today,
        by: TrafficGroup = TrafficGroup.Host,
        appRead: CompletableDeferred<Unit>? = null,
        clearResult: Boolean = true,
        orders: TrafficOrders = TrafficOrders(),
        ranking: Boolean = false,
    ): TrafficDetailsViewModel {
        val vm = TrafficDetailsViewModel(
            filter = filter,
            period = period,
            by = by,
            read = { from, to, group, f, order, limit, offset ->
                requested += order
                pages += limit to offset
                if (group == TrafficGroup.App) appRead?.await()
                read(from, to, group, f, order)
            },
            clearLedger = { clears += 1; clearResult },
            appLabels = labels,
            requestAppLabels = { labelRequests += it },
            today = { today },
            orders = orders,
            ranking = ranking,
        )
        // uiState is WhileSubscribed, as it is under the real screen.
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    @Test
    fun `periods are calendar days, last month across the year`() {
        assertEquals(today.toEpochDay() to today.toEpochDay(), TrafficPeriod.Today.range(today))
        assertEquals(
            LocalDate.of(2026, 1, 1).toEpochDay() to today.toEpochDay(),
            TrafficPeriod.ThisMonth.range(today),
        )
        assertEquals(
            LocalDate.of(2025, 12, 1).toEpochDay() to LocalDate.of(2025, 12, 31).toEpochDay(),
            TrafficPeriod.LastMonth.range(today),
        )
        val march = LocalDate.of(2028, 3, 31)
        assertEquals(
            LocalDate.of(2028, 2, 1).toEpochDay() to LocalDate.of(2028, 2, 29).toEpochDay(),
            TrafficPeriod.LastMonth.range(march),
        )
    }

    @Test
    fun `reads on open, again on every poll and on a new period or grouping`() = runTest {
        val vm = viewModel()
        assertEquals(listOf(Read(today, today, TrafficGroup.Host, TrafficFilter())), reads)
        assertEquals("Host-1", vm.uiState.value.report?.rows?.single()?.name)

        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(2, reads.size)

        vm.onPeriodChange(TrafficPeriod.LastMonth)
        runCurrent()
        assertEquals(
            Read(LocalDate.of(2025, 12, 1), LocalDate.of(2025, 12, 31), TrafficGroup.Host, TrafficFilter()),
            reads.last(),
        )
        assertEquals(TrafficPeriod.LastMonth, vm.uiState.value.period)

        vm.onGroupChange(TrafficGroup.Policy)
        runCurrent()
        assertEquals(TrafficGroup.Policy, reads.last().by)
        assertEquals(TrafficGroup.Policy, vm.uiState.value.by)
    }

    @Test
    fun `a narrowed page groups only by what its filter leaves open`() = runTest {
        val filter = TrafficFilter(host = "example.com")
        val vm = viewModel(filter = filter, by = TrafficGroup.Host)

        assertEquals(
            listOf(TrafficGroup.App, TrafficGroup.Policy, TrafficGroup.Interface),
            vm.uiState.value.groups,
        )
        assertEquals("a pinned grouping falls back to the first open one", TrafficGroup.App, vm.uiState.value.by)
        assertEquals(Read(today, today, TrafficGroup.App, filter), reads.single())

        vm.onGroupChange(TrafficGroup.Host)
        runCurrent()
        assertEquals(TrafficGroup.App, vm.uiState.value.by)
        assertEquals(1, reads.size)

        val narrowed = filter.with(TrafficGroup.App, "org.example.browser").with(TrafficGroup.Policy, "node")
        assertEquals(TrafficFilter(host = "example.com", app = "org.example.browser", policy = "node"), narrowed)
        assertEquals(listOf(TrafficGroup.Interface), narrowed.groups)
    }

    @Test
    fun `apps are named as their labels resolve`() = runTest {
        val vm = viewModel(filter = TrafficFilter(app = "org.example.opened"), by = TrafficGroup.App)
        // Grouped by app it falls back to hosts; the page's own app is asked for.
        assertEquals(listOf("org.example.opened"), labelRequests)

        vm.onGroupChange(TrafficGroup.Policy)
        runCurrent()
        assertEquals(listOf("org.example.opened"), labelRequests)

        val all = viewModel(by = TrafficGroup.App)
        assertEquals(listOf("org.example.opened", "App-3"), labelRequests)
        labels.value = mapOf("App-3" to "Browser")
        runCurrent()
        assertEquals(mapOf("App-3" to "Browser"), all.uiState.value.appLabels)
    }

    @Test
    fun `a failed read shows its error, a failed poll keeps the last report`() = runTest {
        failure = IOException("locked")
        val vm = viewModel()
        assertNull(vm.uiState.value.report)
        assertEquals("locked", vm.uiState.value.error)

        failure = null
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals("Host-2", vm.uiState.value.report?.rows?.single()?.name)
        assertNull(vm.uiState.value.error)

        failure = IOException("gone")
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals("Host-2", vm.uiState.value.report?.rows?.single()?.name)
        assertEquals("gone", vm.uiState.value.error)
    }

    @Test
    fun `a blocked or superseded app read cannot reuse host rows`() = runTest {
        val blocked = CompletableDeferred<Unit>()
        val vm = viewModel(appRead = blocked)
        val old = vm.uiState.value.report!!.rows.single()
        vm.onGroupChange(TrafficGroup.App)
        assertEquals(false, vm.canOpen(TrafficGroup.Host, old))
        runCurrent()
        assertEquals(TrafficGroup.App, vm.uiState.value.by)
        assertNull(vm.uiState.value.report)
        vm.onGroupChange(TrafficGroup.Policy)
        runCurrent()
        blocked.complete(Unit)
        runCurrent()
        assertEquals("Policy-2", vm.uiState.value.report!!.rows.single().name)
    }

    @Test
    fun `yesterday is not a cache for a failed poll today`() = runTest {
        val vm = viewModel()
        val old = vm.uiState.value.report!!.rows.single()
        today = today.plusDays(1)
        assertEquals(false, vm.canOpen(TrafficGroup.Host, old))
        failure = IOException("locked")
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertNull(vm.uiState.value.report)
        assertEquals("locked", vm.uiState.value.error)
    }

    @Test
    fun `clear returning false keeps the report and exposes a retryable failure`() = runTest {
        val vm = viewModel(clearResult = false)
        val old = vm.uiState.value.report
        vm.clear()
        runCurrent()
        assertEquals(true, vm.uiState.value.clearFailed)
        assertEquals(old, vm.uiState.value.report)
        assertEquals(1, reads.size)
    }

    @Test
    fun `clearing deletes the ledger and reads it again`() = runTest {
        val vm = viewModel()
        assertEquals(1, reads.size)

        vm.clear()
        runCurrent()
        assertEquals(1, clears)
        assertEquals(2, reads.size)
    }

    @Test
    fun `home ranking always reads largest first and ignores both page preferences`() = runTest {
        val orders = TrafficOrders()
        orders.select(TrafficPage.Overview, TrafficOrder(TrafficSort.Requests))
        orders.select(TrafficPage.Detail, TrafficOrder(TrafficSort.Name, ascending = true))
        val home = viewModel(by = TrafficGroup.App, orders = orders, ranking = true)
        home.onOrderChange(TrafficOrder(TrafficSort.LastSeen))
        home.onGroupChange(TrafficGroup.Host)
        runCurrent()
        assertEquals(listOf(TrafficOrder(), TrafficOrder()), requested)
        assertEquals(listOf(TOP_TRAFFIC_ROWS to 0, TOP_TRAFFIC_ROWS to 0), pages)
        assertEquals(TrafficOrder(), home.uiState.value.order)
    }

    @Test
    fun `all four groups keep overview order while app to host drilldown starts most recent`() = runTest {
        val orders = TrafficOrders()
        val overview = viewModel(orders = orders)
        assertEquals(TrafficOrder(), requested.single())
        val name = TrafficOrder().select(TrafficSort.Name)
        assertEquals(TrafficOrder(TrafficSort.Name, ascending = true), name)
        overview.onOrderChange(name)
        runCurrent()
        for (group in TrafficGroup.entries) {
            overview.onGroupChange(group)
            runCurrent()
            assertEquals(name, requested.last())
            assertEquals(name, overview.uiState.value.order)
        }
        val detail = viewModel(filter = TrafficFilter(app = "com.example"), orders = orders)
        assertEquals(TrafficGroup.Host, detail.uiState.value.by)
        assertEquals(TrafficOrder(TrafficSort.LastSeen), requested.last())
        val oldest = TrafficOrder(TrafficSort.LastSeen, ascending = true)
        detail.onOrderChange(oldest)
        runCurrent()
        detail.onPeriodChange(TrafficPeriod.LastMonth)
        runCurrent()
        assertEquals(oldest, requested.last())
        assertEquals(name, overview.uiState.value.order)
    }

    @Test
    fun `legacy recent fallback is visible without overwriting the saved preference`() = runTest {
        supportsLastSeen = false
        val orders = TrafficOrders()
        val detail = viewModel(filter = TrafficFilter(network = "Wi-Fi"), orders = orders)
        val recent = TrafficOrder(TrafficSort.LastSeen)
        assertEquals(recent, requested.single())
        assertEquals(false, detail.uiState.value.report?.supportsLastSeen)
        assertEquals(TrafficOrder(), detail.uiState.value.order)
        detail.onOrderChange(recent.copy(ascending = true))
        runCurrent()
        assertEquals(recent, orders.observe(TrafficPage.Detail).value)
        supportsLastSeen = true
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(recent, detail.uiState.value.order)
        assertEquals(true, detail.uiState.value.report?.supportsLastSeen)
    }

    @Test
    fun `a late poll cannot replace the new sort and a queued row click cannot drill into it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val vm = TrafficDetailsViewModel(
            filter = TrafficFilter(), period = TrafficPeriod.Today, by = TrafficGroup.Host,
            read = { _, _, _, _, order, _, _ ->
                if (++calls == 2) withContext(NonCancellable) { gate.await() }
                TrafficReport(rows = listOf(TrafficRow(order.sort.name)), sort = order.sort.wire, order = order.direction)
            },
            clearLedger = { true },
            today = { today },
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        val before = vm.uiState.value
        val row = before.report!!.rows.single()
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(before, vm.uiState.value)
        vm.onOrderChange(TrafficOrder(TrafficSort.Requests))
        assertEquals(false, vm.canOpen(TrafficGroup.Host, row, before))
        runCurrent()
        assertNull(vm.uiState.value.report)
        gate.complete(Unit)
        runCurrent()
        assertEquals("Requests", vm.uiState.value.report?.rows?.single()?.name)
        vm.onOrderChange(TrafficOrder())
        runCurrent()
        assertEquals(false, vm.canOpen(TrafficGroup.Host, row, before))
        assertEquals(true, vm.canOpen(TrafficGroup.Host, vm.uiState.value.report!!.rows.single()))
    }

    private var total = 205

    private fun TestScope.pagedViewModel(): TrafficDetailsViewModel {
        val vm = TrafficDetailsViewModel(
            filter = TrafficFilter(app = "org.example"), period = TrafficPeriod.Today, by = TrafficGroup.Host,
            read = { _, _, _, _, order, limit, offset ->
                pages += limit to offset
                failure?.let { throw it }
                TrafficReport(
                    sort = order.sort.wire, order = order.direction, totalRows = total.toLong(), offset = offset.toLong(),
                    rows = (offset until minOf(total, offset + limit)).map { TrafficRow("read-${pages.size}-$it") },
                )
            },
            today = { today },
            clearLedger = { true },
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    @Test
    fun `next and previous replace the snapshot and reject stale or skipped page clicks`() = runTest {
        val vm = pagedViewModel()
        val first = vm.uiState.value
        assertNull(first.previousOffset)
        assertEquals(100, first.nextOffset)
        vm.onPageChange(first, 200)
        runCurrent()
        assertEquals(listOf(100 to 0), pages)
        vm.onPageChange(first, 100)
        assertEquals(false, vm.canOpen(TrafficGroup.Host, first.report!!.rows.first(), first))
        runCurrent()
        val second = vm.uiState.value
        assertEquals(0, second.previousOffset)
        assertEquals(200, second.nextOffset)
        val secondPage = requireNotNull(second.report)
        assertEquals(100, secondPage.rows.size)
        assertEquals("read-2-100", secondPage.rows.first().name)
        vm.onPageChange(second, 200)
        runCurrent()
        val last = vm.uiState.value
        assertEquals(100, last.previousOffset)
        assertNull(last.nextOffset)
        assertEquals(5, last.report!!.rows.size)
        vm.onPageChange(first, 100)
        runCurrent()
        assertEquals(last, vm.uiState.value)
        vm.onPageChange(last, 100)
        runCurrent()
        assertEquals("read-4-100", vm.uiState.value.report!!.rows.first().name)
        assertEquals(listOf(0, 100, 200, 100), pages.map { it.second })
    }

    @Test
    fun `changing sort group period or clearing from a later page resets its offset`() = runTest {
        val vm = pagedViewModel()
        val actions = listOf<() -> Unit>(
            { vm.onOrderChange(TrafficOrder(TrafficSort.Name, true)) },
            { vm.onGroupChange(TrafficGroup.Policy) },
            { vm.onPeriodChange(TrafficPeriod.ThisMonth) },
            { vm.clear() },
        )
        for (action in actions) {
            vm.onPageChange(vm.uiState.value, 100)
            runCurrent()
            assertEquals(100, vm.uiState.value.offset)
            action()
            runCurrent()
            assertEquals(0, vm.uiState.value.offset)
            assertEquals(100 to 0, pages.last())
        }
    }

    @Test
    fun `a failed page never shows the previous response and a vanished page returns to the beginning`() = runTest {
        val vm = pagedViewModel()
        failure = IOException("read failed")
        vm.onPageChange(vm.uiState.value, 100)
        runCurrent()
        assertNull(vm.uiState.value.report)
        assertEquals(0, vm.uiState.value.previousOffset)
        failure = null
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals("read-3-100", vm.uiState.value.report!!.rows.first().name)
        total = 35
        advanceTimeBy(TrafficDetailsViewModel.POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(0, vm.uiState.value.offset)
        assertEquals(35, vm.uiState.value.report!!.rows.size)
        assertEquals(listOf(0, 100, 100, 100, 0), pages.map { it.second })
    }
}
