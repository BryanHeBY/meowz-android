package io.github.bryanheby.meowz.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.contract.KsuStartupPhase
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.NavRow
import io.github.bryanheby.meowz.android.ui.components.SectionHeader
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import io.github.bryanheby.meowz.android.vpn.ServiceState
import kotlinx.coroutines.launch

@StringRes
internal fun KsuProxyMode.labelRes(): Int = when (this) {
    KsuProxyMode.TPROXY -> R.string.ksu_mode_tproxy
    KsuProxyMode.TUN -> R.string.ksu_mode_tun
    KsuProxyMode.SYSTEM_PROXY -> R.string.ksu_mode_system_proxy
}

@StringRes
internal fun KsuProxyMode.descRes(): Int = when (this) {
    KsuProxyMode.TPROXY -> R.string.ksu_mode_tproxy_desc
    KsuProxyMode.TUN -> R.string.ksu_mode_tun_desc
    KsuProxyMode.SYSTEM_PROXY -> R.string.ksu_mode_system_proxy_desc
}

@Composable
internal fun formatKsuConnectionStatus(status: KsuConnectionStatus): String = when (status) {
    KsuConnectionStatus.Unknown -> stringResource(R.string.ksu_status_unknown)
    KsuConnectionStatus.Connecting -> stringResource(R.string.ksu_status_connecting)
    KsuConnectionStatus.Connected -> stringResource(R.string.ksu_status_connected)
    is KsuConnectionStatus.CleartextBlocked -> stringResource(R.string.ksu_status_cleartext_blocked, status.message)
    is KsuConnectionStatus.SocketMissing -> stringResource(R.string.ksu_status_socket_missing, status.path)
    is KsuConnectionStatus.PermissionDenied -> stringResource(R.string.ksu_status_permission_denied, status.path)
    is KsuConnectionStatus.PeerAuthFailed -> stringResource(R.string.ksu_status_peer_auth_failed, status.message)
    is KsuConnectionStatus.DaemonError -> stringResource(R.string.ksu_status_daemon_error, status.message)
    is KsuConnectionStatus.Unavailable -> stringResource(R.string.ksu_status_unavailable, status.message)
}

@StringRes
internal fun ksuConnectionHintRes(status: KsuConnectionStatus): Int? = when (status) {
    is KsuConnectionStatus.CleartextBlocked -> R.string.ksu_hint_cleartext_blocked
    is KsuConnectionStatus.SocketMissing, is KsuConnectionStatus.Unavailable -> R.string.ksu_daemon_offline_hint
    is KsuConnectionStatus.PermissionDenied -> R.string.ksu_hint_permission_denied
    is KsuConnectionStatus.PeerAuthFailed -> R.string.ksu_hint_peer_auth_failed
    is KsuConnectionStatus.DaemonError -> R.string.ksu_hint_daemon_error
    KsuConnectionStatus.Unknown, KsuConnectionStatus.Connecting, KsuConnectionStatus.Connected -> null
}

private fun KsuConnectionStatus.isOffline(): Boolean =
    this is KsuConnectionStatus.CleartextBlocked ||
        this is KsuConnectionStatus.SocketMissing ||
        this is KsuConnectionStatus.PermissionDenied ||
        this is KsuConnectionStatus.PeerAuthFailed ||
        this is KsuConnectionStatus.DaemonError ||
        this is KsuConnectionStatus.Unavailable

@StringRes
internal fun KsuStartupPhase.titleRes(): Int? = when (this) {
    KsuStartupPhase.WAITING_NETWORK -> R.string.ksu_start_waiting
    KsuStartupPhase.RETRYING -> R.string.ksu_start_retrying
    KsuStartupPhase.FAILED -> R.string.ksu_start_failed
    KsuStartupPhase.RECOVERY_BLOCKED -> R.string.ksu_start_blocked
    KsuStartupPhase.NONE -> null
}

@StringRes
internal fun ksuStartReasonRes(code: String?): Int? = when (code) {
    "network_unavailable" -> R.string.ksu_reason_network_unavailable
    "network_changed" -> R.string.ksu_reason_network_changed
    "packages_unavailable" -> R.string.ksu_reason_packages_unavailable
    "packages_changed" -> R.string.ksu_reason_packages_changed
    "firewall_failed" -> R.string.ksu_reason_firewall
    "recovery_blocked", "cleanup_pending" -> R.string.ksu_reason_recovery
    "profile_invalid" -> R.string.ksu_reason_profile
    "subscription_invalid" -> R.string.ksu_reason_subscription
    "startup_timeout" -> R.string.ksu_reason_timeout
    "listener_failed" -> R.string.ksu_reason_listener
    "engine_failed" -> R.string.ksu_reason_engine
    "tun_failed" -> R.string.ksu_reason_tun
    "proxy_failed" -> R.string.ksu_reason_proxy
    "geoip_failed" -> R.string.ksu_reason_geoip
    "port_in_use" -> R.string.ksu_reason_port
    else -> null
}

/** Capability probes do not establish that this run installed either family. */
internal fun KsuDaemonSnapshot.installedFirewallLabels(unavailable: String): Pair<String, String> =
    (actualFirewallV4?.takeIf(String::isNotBlank) ?: unavailable) to
        (actualFirewallV6?.takeIf(String::isNotBlank) ?: unavailable)

@Composable
internal fun KsuHomeBanner() {
    val control = AppGraph.backend.ksuControl ?: return
    val snapshot by control.snapshot.collectAsStateWithLifecycle()
    val state by AppGraph.backend.runtime.state.collectAsStateWithLifecycle()
    val pending by control.pendingStart.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.meowzAndroid
    val offline = snapshot.connectionStatus.isOffline()
    val reachable = snapshot.connectionStatus == KsuConnectionStatus.Connected
    val phase = if (reachable) snapshot.startupPhase else KsuStartupPhase.NONE
    val failed = phase == KsuStartupPhase.FAILED || phase == KsuStartupPhase.RECOVERY_BLOCKED
    val running = reachable && state == ServiceState.Connected && phase == KsuStartupPhase.NONE
    var stopFailed by remember(phase) { mutableStateOf(false) }
    val statusText = formatKsuConnectionStatus(snapshot.connectionStatus)
    val unavailableLabel = stringResource(R.string.ksu_firewall_none)

    GlassCard(modifier = Modifier.testTag("ksu_home_banner")) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val tint = when {
                    running -> colors.connected
                    offline || failed -> MaterialTheme.colorScheme.error
                    reachable && state == ServiceState.Stopped -> colors.mutedText
                    else -> colors.warning
                }
                Icon(
                    imageVector = when {
                        running -> Icons.Filled.CheckCircle
                        offline || failed -> Icons.Filled.ErrorOutline
                        else -> Icons.Filled.Router
                    },
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    val activeMode = snapshot.actualMode ?: snapshot.desiredMode
                    Text(
                        text = when {
                            pending == false && reachable -> stringResource(R.string.home_disconnecting)
                            phase != KsuStartupPhase.NONE -> stringResource(requireNotNull(phase.titleRes()))
                            running -> stringResource(R.string.ksu_running_mode, stringResource(activeMode.labelRes()))
                            reachable -> stringResource(activeMode.labelRes())
                            else -> statusText
                        },
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.testTag("ksu_startup_phase"),
                    )
                    if (phase != KsuStartupPhase.NONE && pending != false) {
                        val reason = ksuStartReasonRes(snapshot.lastErrorCode)
                            ?: if (failed) R.string.ksu_reason_other else null
                        if (reason != null) {
                            Text(
                                text = stringResource(reason),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (failed) MaterialTheme.colorScheme.error else colors.mutedText,
                                modifier = Modifier.testTag("ksu_startup_reason"),
                            )
                        }
                        if (phase.waiting && snapshot.retryAttempt > 0 && snapshot.retryInSeconds > 0) {
                            Text(
                                stringResource(R.string.ksu_retry_delay, snapshot.retryAttempt, snapshot.retryInSeconds),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.mutedText,
                            )
                        }
                    } else if (running) {
                        val (v4, v6) = snapshot.installedFirewallLabels(unavailableLabel)
                        Text(
                            text = if (activeMode == KsuProxyMode.TPROXY) {
                                stringResource(R.string.ksu_firewall_backends, v4, v6)
                            } else {
                                stringResource(R.string.ksu_ports_summary, snapshot.mixedPort, snapshot.tproxyPort)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedText,
                        )
                    } else if (offline) {
                        val hintRes = ksuConnectionHintRes(snapshot.connectionStatus)
                        if (hintRes != null) {
                            Text(
                                text = stringResource(hintRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.mutedText,
                            )
                        }
                    }
                }
                if (phase.waiting && snapshot.allowAppManage) {
                    TextButton(
                        modifier = Modifier.testTag("ksu_cancel_start"),
                        enabled = pending != false,
                        onClick = {
                            scope.launch {
                                stopFailed = AppGraph.backend.runtime.disconnect(context) != null
                            }
                        },
                    ) {
                        Text(stringResource(R.string.ksu_cancel_start))
                    }
                } else if (offline) {
                    TextButton(onClick = { scope.launch { control.testConnection() } }) {
                        Text(stringResource(R.string.ksu_retry))
                    }
                }
            }

            if (stopFailed && phase.waiting) {
                Text(stringResource(R.string.ksu_cancel_start_failed), color = MaterialTheme.colorScheme.error)
            }

            if (snapshot.connectionStatus == KsuConnectionStatus.Connected &&
                snapshot.actualMode != null &&
                snapshot.actualMode != snapshot.desiredMode
            ) {
                Text(
                    text = stringResource(
                        R.string.ksu_mode_pending_switch,
                        stringResource(snapshot.desiredMode.labelRes()),
                        stringResource(snapshot.actualMode!!.labelRes()),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.warning,
                )
            }

            if (snapshot.connectionStatus == KsuConnectionStatus.Connected && !snapshot.allowAppManage) {
                Text(
                    text = stringResource(R.string.ksu_manage_disabled_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.warning,
                )
            }

            if (snapshot.pendingCleanup.isNotEmpty() && phase != KsuStartupPhase.RECOVERY_BLOCKED) {
                Text(
                    text = stringResource(R.string.ksu_cleanup_pending),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.warning,
                )
            }
            val lastError = snapshot.lastError
            if (!lastError.isNullOrBlank()) {
                Text(
                    text = lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
internal fun KsuSettingsDaemonSection(snackbarHost: SnackbarHostState) {
    val control = AppGraph.backend.ksuControl ?: return
    val snapshot by control.snapshot.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.meowzAndroid

    var modeDialog by remember { mutableStateOf(false) }
    var socketDialog by remember { mutableStateOf(false) }
    var capsDialog by remember { mutableStateOf(false) }
    val testOkMessage = stringResource(R.string.ksu_test_connection_ok)
    val offlineHint = stringResource(R.string.ksu_daemon_offline_hint)
    val readOnlyMessage = stringResource(R.string.ksu_error_read_only)

    SectionHeader(stringResource(R.string.ksu_daemon_section))
    GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        val statusText = formatKsuConnectionStatus(snapshot.connectionStatus)
        val pid = snapshot.pid
        val detail = if (snapshot.connectionStatus == KsuConnectionStatus.Connected && pid != null) {
            stringResource(R.string.ksu_daemon_pid_version, pid, snapshot.daemonVersion.ifBlank { "—" })
        } else {
            statusText
        }
        NavRow(
            icon = Icons.Filled.Refresh,
            modifier = Modifier.testTag("ksu_test_connection"),
            title = stringResource(R.string.ksu_test_connection),
            subtitle = detail,
            onClick = {
                scope.launch {
                    val result = control.testConnection()
                    val msg = result.fold(
                        onSuccess = { testOkMessage },
                        onFailure = { it.message ?: offlineHint },
                    )
                    snackbarHost.showSnackbar(msg)
                }
            },
        )
        if (!snapshot.allowAppManage && snapshot.connectionStatus == KsuConnectionStatus.Connected) {
            Text(
                text = stringResource(R.string.ksu_manage_disabled_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.warning,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        HorizontalDivider(color = colors.border)
        NavRow(
            icon = Icons.Filled.Router,
            title = stringResource(R.string.ksu_mode_title),
            subtitle = stringResource(snapshot.desiredMode.labelRes()),
            onClick = {
                if (snapshot.connectionStatus == KsuConnectionStatus.Connected && !snapshot.allowAppManage) {
                    scope.launch { snackbarHost.showSnackbar(readOnlyMessage) }
                } else {
                    modeDialog = true
                }
            },
        )
        if (snapshot.desiredMode == KsuProxyMode.SYSTEM_PROXY || snapshot.actualMode == KsuProxyMode.SYSTEM_PROXY) {
            HorizontalDivider(color = colors.border)
            val enabled = snapshot.connectionStatus == KsuConnectionStatus.Connected && snapshot.allowAppManage
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(
                        value = snapshot.systemProxyAutoSet,
                        enabled = enabled,
                        role = Role.Switch,
                        onValueChange = { next ->
                            scope.launch {
                                control.setSystemProxyAutoSet(next).onFailure { err ->
                                    snackbarHost.showSnackbar(err.message ?: readOnlyMessage)
                                }
                            }
                        },
                    )
                    .padding(vertical = 4.dp)
                    .testTag("ksu_system_proxy_auto_set"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .background(colors.accent.copy(alpha = 0.10f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.SettingsEthernet,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(17.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ksu_system_proxy_auto_set),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.ksu_system_proxy_auto_set_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedText,
                    )
                }
                Switch(checked = snapshot.systemProxyAutoSet, onCheckedChange = null, enabled = enabled)
            }
        }
        HorizontalDivider(color = colors.border)
        NavRow(
            icon = Icons.Filled.Cable,
            title = stringResource(R.string.ksu_socket_path_title),
            subtitle = snapshot.socketPath,
            onClick = { socketDialog = true },
        )
        HorizontalDivider(color = colors.border)
        NavRow(
            icon = Icons.Filled.Build,
            title = stringResource(R.string.ksu_capabilities_title),
            subtitle = stringResource(R.string.ksu_capabilities_desc),
            onClick = { capsDialog = true },
        )
    }
    Spacer(Modifier.height(8.dp))
    KsuLanSettings(control)

    if (modeDialog) {
        AlertDialog(
            onDismissRequest = { modeDialog = false },
            title = { Text(stringResource(R.string.ksu_mode_title)) },
            confirmButton = {
                TextButton(onClick = { modeDialog = false }) {
                    Text(stringResource(R.string.ksu_close))
                }
            },
            text = {
                Column(Modifier.selectableGroup()) {
                    KsuProxyMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = mode == snapshot.desiredMode,
                                    role = Role.RadioButton,
                                ) {
                                    modeDialog = false
                                    scope.launch {
                                        control.setProxyMode(mode).onFailure { err ->
                                            snackbarHost.showSnackbar(err.message ?: readOnlyMessage)
                                        }
                                    }
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = mode == snapshot.desiredMode, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(mode.labelRes()), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    stringResource(mode.descRes()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.mutedText,
                                )
                            }
                        }
                    }
                }
            },
        )
    }

    if (socketDialog) {
        var draft by remember(snapshot.socketPath) { mutableStateOf(snapshot.socketPath) }
        AlertDialog(
            onDismissRequest = { socketDialog = false },
            title = { Text(stringResource(R.string.ksu_socket_path_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = { draft = KsuDaemonSnapshot.DEFAULT_KSU_SOCKET_PATH }) {
                        Text(stringResource(R.string.ksu_socket_path_reset))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { socketDialog = false }) {
                    Text(stringResource(R.string.ksu_socket_path_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        socketDialog = false
                        val trimmed = draft.trim()
                        scope.launch {
                            if (trimmed.isEmpty() || trimmed == KsuDaemonSnapshot.DEFAULT_KSU_SOCKET_PATH) {
                                control.resetSocketPath()
                            } else {
                                control.updateSocketPath(trimmed)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ksu_socket_path_save))
                }
            },
        )
    }

    if (capsDialog) {
        val supported = stringResource(R.string.ksu_cap_supported)
        val unsupported = stringResource(R.string.ksu_cap_unsupported)
        val noneLabel = stringResource(R.string.ksu_firewall_none)
        val caps = snapshot.capabilities
        AlertDialog(
            onDismissRequest = { capsDialog = false },
            icon = { Icon(Icons.Filled.Info, contentDescription = null) },
            title = { Text(stringResource(R.string.ksu_capabilities_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(R.string.ksu_cap_tproxy_v4, if (caps.tproxyV4) supported else unsupported),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(R.string.ksu_cap_tproxy_v6, if (caps.tproxyV6) supported else unsupported),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(
                            R.string.ksu_firewall_backends,
                            caps.firewallV4Backend ?: noneLabel,
                            caps.firewallV6Backend ?: noneLabel,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(R.string.ksu_cap_tun, if (caps.tunSupported) supported else unsupported),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(R.string.ksu_ports_summary, snapshot.mixedPort, snapshot.tproxyPort),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedText,
                    )
                    HorizontalDivider(color = colors.border, modifier = Modifier.padding(vertical = 4.dp))
                    Text(stringResource(R.string.ksu_cap_diagnostics), style = MaterialTheme.typography.titleSmall)
                    if (caps.diagnostics.isEmpty()) {
                        Text(
                            stringResource(R.string.ksu_cap_no_diagnostics),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedText,
                        )
                    } else {
                        caps.diagnostics.forEach { line ->
                            Text(line, style = MaterialTheme.typography.bodySmall, color = colors.mutedText)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { capsDialog = false }) {
                    Text(stringResource(R.string.ksu_close))
                }
            },
        )
    }
}
