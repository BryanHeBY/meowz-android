package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.traffic.TrafficRow
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import io.github.bryanheby.meowz.android.ui.screens.home.TOP_TRAFFIC_ROWS
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The spans of days the page shows, as calendar days on the device. */
enum class TrafficPeriod {
    Today,
    ThisMonth,
    LastMonth,
    ;

    /** The first and last day, both included, as `LocalDate.toEpochDay()`. */
    fun range(today: LocalDate): Pair<Long, Long> = when (this) {
        Today -> today.toEpochDay() to today.toEpochDay()
        ThisMonth -> today.withDayOfMonth(1).toEpochDay() to today.toEpochDay()
        LastMonth -> {
            val first = today.withDayOfMonth(1).minusMonths(1)
            first.toEpochDay() to first.plusMonths(1).minusDays(1).toEpochDay()
        }
    }
}

/** The rows a page is narrowed to: those of one host, app, policy or network, or several. */
@Immutable
data class TrafficFilter(
    val host: String? = null,
    val app: String? = null,
    val policy: String? = null,
    val network: String? = null,
) {
    /** The groupings the filter does not pin, which the page can still group by. */
    val groups: List<TrafficGroup>
        get() = TrafficGroup.entries.filter { group -> valueOf(group) == null }

    fun valueOf(group: TrafficGroup): String? = when (group) {
        TrafficGroup.Host -> host
        TrafficGroup.App -> app
        TrafficGroup.Policy -> policy
        TrafficGroup.Interface -> network
    }

    /** Also narrowed to the row [name] of [group]. */
    fun with(group: TrafficGroup, name: String): TrafficFilter = when (group) {
        TrafficGroup.Host -> copy(host = name)
        TrafficGroup.App -> copy(app = name)
        TrafficGroup.Policy -> copy(policy = name)
        TrafficGroup.Interface -> copy(network = name)
    }
}

@Immutable
data class TrafficDetailsUiState(
    val period: TrafficPeriod = TrafficPeriod.Today,
    val by: TrafficGroup = TrafficGroup.Host,
    /** What the page can group by; one when the filter pins the others. */
    val groups: List<TrafficGroup> = TrafficGroup.entries,
    /** Null until the first read. */
    val report: TrafficReport? = null,
    /** Last read error, including a failed refresh of a cached report. */
    val error: String? = null,
    /** The names of the apps on the page, by package, as they resolve. */
    val appLabels: Map<String, String> = emptyMap(),
    val clearFailed: Boolean = false,
    /** Actual order of the displayed rows. Legacy ledgers fall back to bytes. */
    val order: TrafficOrder = TrafficOrder(),
    val nowMillis: Long = 0,
    val offset: Int = 0,
    internal val requestId: Long = 0,
    internal val days: Pair<Long, Long>? = null,
) {
    val previousOffset: Int?
        get() = if (offset > 0 && (report != null || error != null)) {
            (offset - TrafficDetailsViewModel.PAGE_SIZE).coerceAtLeast(0)
        } else null

    val nextOffset: Int?
        get() {
            val page = report ?: return null
            val total = page.totalRows ?: return null
            val end = offset.toLong() + page.rows.size
            return if (page.rows.isNotEmpty() && end < total && end <= Int.MAX_VALUE) end.toInt() else null
        }
}

/**
 * The engine's traffic ledger for one span of days, grouped by host, app,
 * policy or network, optionally narrowed by [filter] — a row picked on the
 * page before. Apps are named from [appLabels], which grows as the
 * packages [requestAppLabels] is given resolve. Read from the database the engine keeps in its home, so it
 * also opens while the VPN is down; re-read every [POLL_INTERVAL_MS] while
 * shown, as the engine writes about once a minute.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrafficDetailsViewModel(
    val filter: TrafficFilter,
    period: TrafficPeriod,
    by: TrafficGroup,
    private val read: suspend (
        from: Long, to: Long, by: TrafficGroup, filter: TrafficFilter, order: TrafficOrder, limit: Int, offset: Int,
    ) -> TrafficReport,
    private val clearLedger: suspend () -> Boolean,
    private val appLabels: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap()),
    private val requestAppLabels: (Iterable<String>) -> Unit = {},
    private val today: () -> LocalDate = LocalDate::now,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val orders: TrafficOrders = TrafficOrders(),
    ranking: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    companion object {
        const val POLL_INTERVAL_MS = 15_000L
        const val PAGE_SIZE = 100
    }

    private val page = when {
        ranking -> TrafficPage.Home
        filter == TrafficFilter() -> TrafficPage.Overview
        else -> TrafficPage.Detail
    }
    private val preference = orders.observe(page)
    private val limit = if (ranking) TOP_TRAFFIC_ROWS else PAGE_SIZE
    private data class Request(
        val period: TrafficPeriod,
        val by: TrafficGroup,
        val order: TrafficOrder,
        val id: Long,
        val offset: Int = 0,
    ) {
        fun reordered(next: TrafficOrder): Request =
            if (order == next) this else copy(order = next, offset = 0, id = id + 1)
    }
    private data class Read(
        val request: Request,
        val days: Pair<Long, Long>,
        val report: TrafficReport? = null,
        val error: String? = null,
        val nowMillis: Long = 0,
    )

    private val selection = MutableStateFlow(
        Request(period, by.takeIf { it in filter.groups } ?: filter.groups.first(), preference.value, 0),
    )
    private val clearFailed = MutableStateFlow(false)
    private var clearing = false

    // A resumed screen needs its rows during the first poll so LazyColumn
    // can restore the visible row by key. Never reuse across queries or days.
    private var last: Read? = null
    private val reads = selection.transformLatest { request ->
        var first = true
        while (true) {
            val days = request.period.range(today())
            if (request.offset > 0 && last?.days != days) {
                selection.compareAndSet(request, request.copy(offset = 0, id = request.id + 1))
                return@transformLatest
            }
            val cached = last?.takeIf { it.request == request && it.days == days }
            if (first || cached == null) emit(cached ?: Read(request, days))
            first = false
            val result = try {
                val report = read(days.first, days.second, request.by, filter, request.order, limit, request.offset)
                check(report.offset == request.offset.toLong() && report.rows.size <= limit) {
                    "Unexpected traffic ledger page"
                }
                Read(request, days, report, nowMillis = clock())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Read(request, days, cached?.report, e.message ?: e.javaClass.simpleName, clock())
            }
            if (request != selection.value) return@transformLatest
            if (days != request.period.range(today())) continue
            // Each poll is a fresh snapshot. An expired last page must not
            // keep showing rows from the previous snapshot or append to them.
            if (request.offset > 0 && result.error == null && result.report?.rows?.isEmpty() == true &&
                (result.report.totalRows ?: 0L) <= request.offset
            ) {
                selection.compareAndSet(request, request.copy(offset = 0, id = request.id + 1))
                return@transformLatest
            }
            if (request.by == TrafficGroup.App && result.error == null) {
                requestAppLabels(result.report!!.rows.map { it.name })
            }
            last = result
            emit(result)
            delay(pollIntervalMs)
        }
    }

    init {
        filter.app?.let { requestAppLabels(listOf(it)) }
        viewModelScope.launch {
            preference.collect { order ->
                selection.update { it.reordered(order) }
            }
        }
    }

    val uiState: StateFlow<TrafficDetailsUiState> = combine(
        selection, reads, appLabels, clearFailed,
    ) { request, read, labels, failed ->
        val current = read.takeIf { it.request == request && it.days == request.period.range(today()) }
        val fallback = request.order.sort == TrafficSort.LastSeen && current?.report?.supportsLastSeen == false
        TrafficDetailsUiState(
            period = request.period, by = request.by, groups = filter.groups,
            report = current?.report, error = current?.error, appLabels = labels, clearFailed = failed,
            requestId = request.id, days = current?.days,
            order = if (fallback) TrafficOrder() else request.order,
            nowMillis = current?.nowMillis ?: 0,
            offset = request.offset,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        TrafficDetailsUiState(period = period, by = selection.value.by, groups = filter.groups, order = preference.value),
    )

    /** A click queued while the old frame is still on screen must not open a new filter. */
    fun canOpen(group: TrafficGroup, row: TrafficRow, shown: TrafficDetailsUiState = uiState.value): Boolean {
        val current = selection.value
        return !clearing && row.name.isNotEmpty() && filter.groups.size > 1 &&
            current.id == shown.requestId && current.by == group && current.order == preference.value &&
            shown.days == current.period.range(today()) && uiState.value.report?.rows?.contains(row) == true
    }

    fun onOrderChange(order: TrafficOrder) {
        if (order.sort == TrafficSort.LastSeen && uiState.value.report?.supportsLastSeen == false) return
        orders.select(page, order)
        selection.update { it.reordered(preference.value) }
    }

    fun onPeriodChange(period: TrafficPeriod) {
        selection.update { if (it.period == period) it else it.copy(period = period, offset = 0, id = it.id + 1) }
    }

    fun onGroupChange(group: TrafficGroup) {
        if (group in filter.groups) {
            selection.update { if (it.by == group) it else it.copy(by = group, offset = 0, id = it.id + 1) }
        }
    }

    /** Accept only a neighbour of the displayed page, once per query. */
    fun onPageChange(shown: TrafficDetailsUiState, offset: Int) {
        val current = selection.value
        if (page == TrafficPage.Home || clearing || current.id != shown.requestId ||
            shown.days != current.period.range(today()) || current.order != preference.value
        ) return
        if (offset != shown.previousOffset && offset != shown.nextOffset) return
        selection.compareAndSet(current, current.copy(offset = offset, id = current.id + 1))
    }

    fun clear() {
        if (clearing) return
        clearing = true
        viewModelScope.launch {
            try {
                val cleared = clearLedger()
                clearFailed.value = !cleared
                if (cleared) selection.update { it.copy(offset = 0, id = it.id + 1) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                clearFailed.value = true
            } finally {
                clearing = false
            }
        }
    }
}
