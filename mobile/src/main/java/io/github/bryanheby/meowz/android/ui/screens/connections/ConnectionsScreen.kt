package io.github.bryanheby.meowz.android.ui.screens.connections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.Connection
import io.github.bryanheby.meowz.android.api.ControllerAccess
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.controllerStatus
import io.github.bryanheby.meowz.android.ui.components.ControllerMessage
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidTextStyles
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import io.github.bryanheby.meowz.android.ui.util.Formatters
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One row of the list: an open connection, or one that closed after [lastSeenAtMillis]. */
data class ConnectionRow(
    val connection: Connection,
    /** When a poll last listed it, once it has closed; null while it is open. */
    val lastSeenAtMillis: Long? = null,
    val bytesPerSecond: Long? = null,
)

data class ConnectionsUiState(
    val rows: List<ConnectionRow> = emptyList(),
    val query: String = "",
    /** Display names of the apps behind [rows], by package, as they resolve. */
    val appLabels: Map<String, String> = emptyMap(),
    val status: ControllerStatus = ControllerStatus.Loading,
) {
    val visibleRows: List<ConnectionRow>
        get() = rows.filter { it.connection.matches(query, appLabelOf(it.connection)) }

    /** The name of the app that opened [connection], once known. */
    fun appLabelOf(connection: Connection): String? = connection.appPackage?.let(appLabels::get)

    val hasActive: Boolean get() = rows.any { it.lastSeenAtMillis == null }

    val hasClosed: Boolean get() = rows.any { it.lastSeenAtMillis != null }
}

private fun Connection.matches(query: String, appLabel: String?): Boolean {
    if (query.isBlank()) return true
    return metadata.host.contains(query, ignoreCase = true) ||
        metadata.sniffHost.contains(query, ignoreCase = true) ||
        metadata.destinationIP.contains(query, ignoreCase = true) ||
        metadata.process.contains(query, ignoreCase = true) ||
        appLabel?.contains(query, ignoreCase = true) == true
}

internal enum class ConnectionOrder(val label: Int) {
    Activity(R.string.flow_activity),
    Start(R.string.flow_start),
    Bytes(R.string.flow_bytes),
    Rate(R.string.flow_rate),
}

internal fun List<ConnectionRow>.orderedBy(key: ConnectionOrder): List<ConnectionRow> {
    // Parse once per row, not per comparison. A vanished flow's observation
    // time only bounds its lifetime; it is not an activity or closure event.
    val starts = associate { row -> row.connection.id to
        runCatching { Instant.parse(row.connection.start).toEpochMilli() }.getOrNull() }
    return sortedWith(compareByDescending<ConnectionRow> {
        val c = it.connection
        when (key) {
            ConnectionOrder.Start -> starts[c.id]
            ConnectionOrder.Activity -> c.lastSeen
            ConnectionOrder.Bytes -> c.upload + c.download
            ConnectionOrder.Rate -> it.bytesPerSecond
        }
    }.thenByDescending { starts[it.connection.id] }.thenBy { it.connection.id })
}

internal fun ConnectionLists.rows(order: ConnectionOrder = ConnectionOrder.Activity): List<ConnectionRow> =
    (active.map { ConnectionRow(it, bytesPerSecond = rates[it.id]) } +
        recent.map { ConnectionRow(it.connection, it.lastSeenAtMillis) }).orderedBy(order)

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsViewModel(
    private val controller: ControllerAccess,
    private val apiForSession: (ControllerSession) -> MeowzAndroidApi,
    private val recentConnections: RecentConnectionsStore,
    private val appLabels: AppLabels,
) : ViewModel() {
    private val query = MutableStateFlow("")
    private val reload = MutableStateFlow(0L)
    private val _closeFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val closeFailed = _closeFailed.asSharedFlow()

    private val polling = reload.flatMapLatest {
        connectionsPolling(controller, recentConnections) { session -> apiForSession(session).connections().connections }
    }

    val uiState: StateFlow<ConnectionsUiState> =
        combine(recentConnections.lists, query, polling, appLabels.labels) { lists, search, status, labels ->
            val rows = lists.rows()
            appLabels.request(rows.mapNotNull { it.connection.appPackage })
            ConnectionsUiState(rows = rows, query = search, appLabels = labels, status = status)
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            ConnectionsUiState(rows = recentConnections.lists.value.rows(), appLabels = appLabels.labels.value),
        )

    fun onQueryChange(value: String) { query.value = value }

    fun retry() { reload.update { it + 1 } }

    fun closeAll() {
        val session = controller.session ?: return
        if (!recentConnections.hasActiveIn(session.runId)) return
        viewModelScope.launch {
            try {
                controller.write(session) { apiForSession(session).closeAllConnections() }
                recentConnections.closeAllLocal()
            } catch (_: MeowzAndroidApiException) {
                if (controller.isCurrent(session)) _closeFailed.tryEmit(Unit)
            }
        }
    }

    fun clearClosed() { recentConnections.clearRecent() }
}

private const val POLL_INTERVAL_MS = 1_000L
private const val FAILED_POLL_INTERVAL_MS = 5_000L

/** Starts and stops with the screen collecting it. Only a successful poll updates live history. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun connectionsPolling(
    controller: ControllerAccess,
    store: RecentConnectionsStore,
    getConnections: suspend (ControllerSession) -> List<Connection>,
): Flow<ControllerStatus> = controller.lifecycle.flatMapLatest { vpn ->
    val session = vpn.session
    if (session == null) {
        if (vpn.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Stopping ||
            vpn.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Stopped
        ) {
            store.onEngineRun(null)
        }
        flowOf(vpn.controllerStatus)
    } else {
        store.onEngineRun(session.runId)
        flow {
            emit(ControllerStatus.Loading)
            var loaded = store.lists.value.active.isNotEmpty()
            while (true) {
                val ticket = store.snapshotTicket()
                try {
                    val connections = controller.read(session) { getConnections(session) }
                    store.onSnapshot(connections, ticket)
                    loaded = true
                    emit(ControllerStatus.Ready)
                    delay(POLL_INTERVAL_MS)
                } catch (e: MeowzAndroidApiException) {
                    controller.requireCurrent(session)
                    emit(if (loaded) ControllerStatus.Stale else ControllerStatus.Failed)
                    if (e !is MeowzAndroidApiException.Unreachable) break
                    delay(FAILED_POLL_INTERVAL_MS)
                }
            }
        }
    }
}.buffer(0)

@Composable
fun ConnectionsScreen(
    state: ConnectionsUiState,
    contentPadding: PaddingValues,
    onQueryChange: (String) -> Unit,
    onOpen: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(top = contentPadding.calculateTopPadding()),
    ) {
        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            placeholder = { Text(stringResource(R.string.flow_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(8.dp))

        var sort by rememberSaveable { mutableStateOf(ConnectionOrder.Activity) }
        var menu by remember { mutableStateOf(false) }
        Box(Modifier.padding(horizontal = 12.dp)) {
            TextButton(onClick = { menu = true }, modifier = Modifier.testTag("connection_order")) {
                Text(stringResource(sort.label) + " ↓")
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                ConnectionOrder.entries.forEach { choice ->
                    DropdownMenuItem(
                        text = { Text(stringResource(choice.label)) },
                        onClick = { sort = choice; menu = false },
                    )
                }
            }
        }
        val rows = remember(state, sort) {
            if (sort == ConnectionOrder.Activity) state.visibleRows else state.visibleRows.orderedBy(sort)
        }
        if (state.status != ControllerStatus.Ready) {
            Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                ControllerMessage(state.status, onRetry)
            }
        }
        if (rows.isEmpty() && state.status == ControllerStatus.Ready) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.connections_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.meowzAndroid.mutedText,
                )
            }
        } else {
            LazyColumn(
                // The bottom inset goes inside the list, as on the other screens, so rows
                // scroll under the transparent navigation bar instead of stopping above it.
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = contentPadding.calculateBottomPadding() + 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(rows, key = { it.connection.id }) { row ->
                    ConnectionCard(
                        row = row,
                        appLabel = state.appLabelOf(row.connection),
                        onOpen = { onOpen(row.connection.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(row: ConnectionRow, appLabel: String?, onOpen: () -> Unit) {
    val colors = MaterialTheme.meowzAndroid
    val connection = row.connection
    val lastSeen = row.lastSeenAtMillis
    val elapsed = if (lastSeen == null) {
        Formatters.elapsedSince(connection.start)
    } else {
        Formatters.elapsedSince(connection.start, Instant.ofEpochMilli(lastSeen))
    }

    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = onOpen,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = connection.address,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            if (lastSeen == null) {
                Text(
                    text = stringResource(R.string.connection_detail_active),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.connected,
                    modifier = Modifier.testTag("connection_status_active"),
                )
            } else {
                Text(
                    text = stringResource(R.string.flow_observed, Formatters.clockTime(lastSeen)),
                    style = MaterialTheme.typography.labelMedium.merge(MeowzAndroidTextStyles.monoDigits),
                    color = colors.mutedText,
                    modifier = Modifier.testTag("connection_status_closed"),
                )
            }
        }
        // Which app, then where the policy sent it: "Chrome · Proxy → HK-01".
        val route = listOfNotNull(
            appLabel,
            connection.chains.reversed().joinToString(" → ").ifEmpty { null },
        ).joinToString(" · ")
        if (route.isNotEmpty()) {
            Text(
                text = route,
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = buildString {
                append("↑ ${Formatters.bytes(connection.upload)}")
                append("  ↓ ${Formatters.bytes(connection.download)}")
                row.bytesPerSecond?.let { append("  ${Formatters.rate(it)}") }
                if (elapsed.isNotEmpty()) append("  $elapsed")
            },
            style = MaterialTheme.typography.bodySmall.merge(MeowzAndroidTextStyles.monoDigits),
            color = colors.mutedText,
        )
    }
}

/** `host:port`, or the destination IP's when the flow has no host name. */
internal val Connection.address: String
    get() {
        // New engines choose the reported authority themselves. Older
        // controllers may only supply the independently observed sniffHost.
        val m = metadata
        val host = when {
            m.hostSource != null && m.host.isNotBlank() -> m.host
            m.host.isNotBlank() && m.host != m.destinationIP && m.dnsMode != "mapping" -> m.host
            m.sniffHost.isNotBlank() -> m.sniffHost
            else -> m.host.ifBlank { m.destinationIP }
        }
        val label = if (':' in host && !host.startsWith("[")) "[$host]" else host
        return if (m.destinationPort.isEmpty()) label else "$label:${m.destinationPort}"
    }

/** The app bar's menu: close every open connection, or forget the closed ones. */
@Composable
fun ConnectionsActions(
    hasActive: Boolean,
    hasClosed: Boolean,
    onCloseAll: () -> Unit,
    onClearClosed: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmCloseAll by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    if (hasActive || hasClosed) {
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("connections_menu")) {
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.common_more_options))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (hasActive) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.connections_close_all), color = MaterialTheme.meowzAndroid.danger) },
                        onClick = { menuOpen = false; confirmCloseAll = true },
                        modifier = Modifier.testTag("connections_close_all"),
                    )
                }
                if (hasClosed) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.connections_recent_clear)) },
                        onClick = { menuOpen = false; confirmClear = true },
                        modifier = Modifier.testTag("connections_clear_closed"),
                    )
                }
            }
        }
    }
    if (confirmCloseAll) {
        AlertDialog(
            onDismissRequest = { confirmCloseAll = false },
            title = { Text(stringResource(R.string.connections_close_all_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirmCloseAll = false; onCloseAll() }) {
                    Text(stringResource(R.string.connections_close_all))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmCloseAll = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.connections_recent_clear_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; onClearClosed() }) {
                    Text(stringResource(R.string.connections_recent_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}
