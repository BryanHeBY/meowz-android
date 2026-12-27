package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.traffic.TrafficRow
import io.github.bryanheby.meowz.android.traffic.TrafficSort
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
    internal val requestId: Long = 0,
    internal val days: Pair<Long, Long>? = null,
)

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
    private val read: suspend (Long, Long, TrafficGroup, TrafficFilter, TrafficOrder) -> TrafficReport,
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
    }

    private val page = when {
        ranking -> TrafficPage.Home
        filter == TrafficFilter() -> TrafficPage.Overview
        else -> TrafficPage.Detail
    }
    private val preference = orders.observe(page)
    private data class Request(
        val period: TrafficPeriod,
        val by: TrafficGroup,
        val order: TrafficOrder,
        val id: Long,
    )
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
            val cached = last?.takeIf { it.request == request && it.days == days }
            if (first || cached == null) emit(cached ?: Read(request, days))
            first = false
            val result = try {
                val report = read(days.first, days.second, request.by, filter, request.order)
                Read(request, days, report, nowMillis = clock())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Read(request, days, cached?.report, e.message ?: e.javaClass.simpleName, clock())
            }
            if (request != selection.value) return@transformLatest
            if (days != request.period.range(today())) continue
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
                selection.update { if (it.order == order) it else it.copy(order = order, id = it.id + 1) }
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
        selection.update { if (it.order == preference.value) it else it.copy(order = preference.value, id = it.id + 1) }
    }

    fun onPeriodChange(period: TrafficPeriod) {
        selection.update { if (it.period == period) it else it.copy(period = period, id = it.id + 1) }
    }

    fun onGroupChange(group: TrafficGroup) {
        if (group in filter.groups) selection.update { if (it.by == group) it else it.copy(by = group, id = it.id + 1) }
    }

    fun clear() {
        if (clearing) return
        clearing = true
        viewModelScope.launch {
            try {
                val cleared = clearLedger()
                clearFailed.value = !cleared
                if (cleared) selection.update { it.copy(id = it.id + 1) }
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
