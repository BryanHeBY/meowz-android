package io.github.bryanheby.meowz.android.ui.screens.traffic

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.contract.MeowzRuntimeController
import io.github.bryanheby.meowz.android.contract.MeowzTrafficHistoryStore
import io.github.bryanheby.meowz.android.repo.TrafficTotals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch

/** The Traffic page's data usage cards. */
@Immutable
data class TrafficUiState(
    val today: TrafficTotals = TrafficTotals.Zero,
    val thisMonth: TrafficTotals = TrafficTotals.Zero,
    val loaded: Boolean = false,
    val readFailed: Boolean = false,
)

class TrafficViewModel(
    private val vpn: MeowzRuntimeController,
    private val history: MeowzTrafficHistoryStore,
) : ViewModel() {

    private val data = MutableStateFlow(TrafficUiState())
    private val reading = Mutex()
    val uiState: StateFlow<TrafficUiState> = data.asStateFlow()

    init {
        viewModelScope.launch {
            // A daemon reconnect can leave traffic counters at zero.
            combine(vpn.lifecycle, vpn.traffic) { _, _ -> Unit }.collect { refreshTotals() }
        }
        viewModelScope.launch {
            try {
                history.prune()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Pruning is independent of the availability of existing totals.
            }
        }
    }

    fun retry() {
        viewModelScope.launch { refreshTotals() }
    }

    private suspend fun refreshTotals() = reading.withLock {
        data.value = data.value.readUsage(history)
    }
}

internal suspend fun TrafficUiState.readUsage(history: MeowzTrafficHistoryStore): TrafficUiState = try {
    val totals = history.periods()
    TrafficUiState(totals.today, totals.thisMonth, loaded = true)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    copy(readFailed = true)
}
