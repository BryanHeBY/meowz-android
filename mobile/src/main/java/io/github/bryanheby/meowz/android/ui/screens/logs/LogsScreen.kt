package io.github.bryanheby.meowz.android.ui.screens.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.ControllerAccess
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.controllerStatus
import io.github.bryanheby.meowz.android.api.LogEntry
import io.github.bryanheby.meowz.android.ui.components.ControllerMessage
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn

/**
 * Live engine logs.
 *
 * Reads the controller's `/logs` websocket rather than the old `nativeGetLogs`
 * JNI call: that drained a per-process Rust ring buffer from the UI process,
 * while the engine runs in `:vpn` — so it could only ever have returned empty.
 */
data class LogsUiState(
    val logs: List<LogEntry> = emptyList(),
    val status: ControllerStatus = ControllerStatus.Loading,
    // Payload and time can both repeat. Even a full window of 500 identical
    // lines must produce a distinct state and a distinct key for the next one.
    val newestId: Long = logs.size.toLong(),
) {
    internal fun receive(entry: LogEntry?): LogsUiState = if (entry == null) {
        // A successful websocket upgrade carries no line.
        copy(status = ControllerStatus.Ready)
    } else {
        LogsUiState((logs + entry).takeLast(500), ControllerStatus.Ready, newestId + 1)
    }

    /** Presentation always indexes from the newest edge. Storage stays chronological. */
    internal fun rowKey(index: Int): Long = newestId - index
    internal fun row(index: Int): LogEntry = logs[logs.lastIndex - index]
}

internal enum class LogOrder(val reverseLayout: Boolean) {
    NewestAtBottom(true),
    NewestAtTop(false),
    ;

    fun toggle(): LogOrder = if (this == NewestAtTop) NewestAtBottom else NewestAtTop

    companion object {
        fun restore(saved: String?): LogOrder = entries.firstOrNull { it.name == saved } ?: NewestAtBottom
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModel(controller: ControllerAccess, apiForSession: (ControllerSession) -> MeowzAndroidApi) : ViewModel() {
    private val reload = MutableStateFlow(0L)
    private var newestId = 0L

    val uiState: StateFlow<LogsUiState> = controller.lifecycle.flatMapLatest { vpn ->
        val session = vpn.session ?: return@flatMapLatest flowOf(LogsUiState(status = vpn.controllerStatus))
        reload.flatMapLatest {
            flow {
                var connected = false
                var failures = 0
                var window = LogsUiState(newestId = newestId)
                emit(window)
                try {
                    apiForSession(session).logStream { error, backoff ->
                        controller.requireCurrent(session)
                        if (connected) emit(window.copy(status = ControllerStatus.Stale))
                        (connected || ++failures < MAX_STARTUP_ATTEMPTS) &&
                            controller.retryTransport(session, error, backoff)
                    }.collect { event ->
                        controller.requireCurrent(session)
                        connected = true
                        window = window.receive(event.entry)
                        newestId = window.newestId
                        emit(window)
                    }
                } catch (_: IOException) {
                    controller.requireCurrent(session)
                    emit(window.copy(status = if (connected) ControllerStatus.Stale else ControllerStatus.Failed))
                }
            }
        }.buffer(0)
    }.buffer(0).stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), LogsUiState())

    fun retry() { reload.update { it + 1 } }

    private companion object {
        const val MAX_STARTUP_ATTEMPTS = 4
    }
}

@Composable
internal fun LogsScreen(
    state: LogsUiState,
    onRetry: () -> Unit,
    autoScroll: Boolean,
    order: LogOrder,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val logs = state.logs
    val listState = rememberLazyListState()

    val hasStatus = state.status != ControllerStatus.Ready
    LaunchedEffect(state.newestId, autoScroll, order, hasStatus) {
        if (autoScroll && logs.isNotEmpty()) {
            // Item zero always lies at the live edge. Request the next layout
            // directly rather than restarting an animation for every message.
            listState.requestScrollToItem(0)
        }
    }

    if (logs.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize().padding(contentPadding),
            contentAlignment = Alignment.Center,
        ) {
            if (hasStatus) {
                ControllerMessage(state.status, onRetry)
            } else {
                Text(
                    text = stringResource(R.string.logs_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.meowzAndroid.mutedText,
                )
            }
        }
        return
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().testTag("logs_list"),
        reverseLayout = order.reverseLayout,
        verticalArrangement = Arrangement.Top,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
    ) {
        // Keep the controller notice visually above the rows in either direction.
        if (hasStatus && !order.reverseLayout) item(key = "status") { ControllerMessage(state.status, onRetry) }
        items(count = logs.size, key = state::rowKey) { index ->
            val entry = state.row(index)
            val colors = MaterialTheme.meowzAndroid
            val tint = when (entry.type.lowercase()) {
                "error" -> colors.danger
                "warning", "warn" -> colors.warning
                "info" -> colors.accent
                else -> colors.mutedText
            }
            Text(
                text = "${entry.type.uppercase().padEnd(5)} ${entry.payload}",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = tint,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            )
        }
        if (hasStatus && order.reverseLayout) item(key = "status") { ControllerMessage(state.status, onRetry) }
    }
}

@Composable
internal fun LogsActions(
    autoScroll: Boolean,
    order: LogOrder,
    onToggleOrder: () -> Unit,
    onToggleAutoScroll: () -> Unit,
) {
    TextButton(onClick = onToggleOrder, modifier = Modifier.testTag("logs_order")) {
        Text(stringResource(if (order.reverseLayout) R.string.logs_newest_bottom else R.string.logs_newest_top))
    }
    IconButton(onClick = onToggleAutoScroll, modifier = Modifier.testTag("logs_follow")) {
        Icon(
            imageVector = when {
                autoScroll -> Icons.Filled.Pause
                order.reverseLayout -> Icons.Filled.VerticalAlignBottom
                else -> Icons.Filled.VerticalAlignTop
            },
            contentDescription = stringResource(if (autoScroll) R.string.logs_pause_scroll else R.string.logs_auto_scroll),
        )
    }
}
