package io.github.bryanheby.meowz.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuDaemonControl
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuLanInterface
import io.github.bryanheby.meowz.android.contract.KsuLanMode
import io.github.bryanheby.meowz.android.contract.KsuLanPolicy
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.ksu.KsuHttpException
import io.github.bryanheby.meowz.android.ksu.KsuRevisionConflictException
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.SectionHeader
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@StringRes
private fun KsuLanMode.title() =
    if (this == KsuLanMode.EXPLICIT) R.string.ksu_lan_explicit else R.string.ksu_lan_forward

@StringRes
private fun lanSaveError(error: Throwable) = when {
    error is KsuRevisionConflictException -> R.string.ksu_lan_error_conflict
    error is KsuHttpException && error.code in 400..422 -> R.string.ksu_lan_error_input
    else -> R.string.ksu_lan_error_apply
}

/**
 * Network discovery and installation are daemon-owned. Foreground refreshes
 * read the status only. They must never restart the proxy or rewrite settings.
 */
@Composable
internal fun KsuLanSettings(control: KsuDaemonControl, modes: List<KsuLanMode> = KsuLanMode.entries) {
    val snapshot by control.snapshot.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var fresh by remember(control) { mutableStateOf(false) }
    var editor by remember(snapshot.socketPath, snapshot.pid) { mutableStateOf<KsuLanEditor?>(null) }
    var saving by remember(control) { mutableStateOf(false) }
    var failure by remember(snapshot.socketPath, snapshot.pid) { mutableStateOf<Int?>(null) }
    LaunchedEffect(control, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                while (true) {
                    fresh = control.refreshNetworkStatus().isSuccess
                    delay(3_000)
                }
            } finally {
                fresh = false
            }
        }
    }
    val online = snapshot.connectionStatus == KsuConnectionStatus.Connected && fresh
    val editable = online && snapshot.allowAppManage && !saving && snapshot.lan != null

    fun save(base: KsuDaemonSnapshot, mode: KsuLanMode, policy: KsuLanPolicy) {
        if (saving) return
        saving = true
        failure = null
        scope.launch {
            try {
                val result = control.setLanPolicy(base, mode, policy)
                failure = result.exceptionOrNull()?.let(::lanSaveError)
                if (result.isSuccess || result.exceptionOrNull() is KsuRevisionConflictException) editor = null
            } finally {
                saving = false
            }
        }
    }

    SectionHeader(stringResource(R.string.ksu_lan_header))
    if (editor == null) failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    for (mode in modes) {
        LanPolicyCard(snapshot, mode, online, editable) { enable ->
            failure = null
            val policy = snapshot.lan?.policy(mode) ?: return@LanPolicyCard
            if (enable == false) {
                // Disable in one action. Keep all choices for the next explicit enable.
                save(snapshot, mode, policy.copy(enabled = false))
            } else {
                editor = KsuLanEditor(snapshot, mode, enable ?: policy.enabled)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    editor?.let { draft ->
        LanPolicyDialog(
            draft = draft,
            interfaces = snapshot.lan?.interfaces.orEmpty(),
            enabled = editable,
            saving = saving,
            failure = failure,
            change = { editor = it; failure = null },
            cancel = { editor = null; failure = null },
            save = { save(draft.base, draft.mode, it) },
        )
    }
}

// A stopped engine has no live rows. Its durable ingress receipt still
// takes precedence over a disabled preference until withdrawal is confirmed.
internal fun KsuDaemonSnapshot.awaitingWithdrawal(mode: KsuLanMode): Boolean =
    mode == KsuLanMode.FORWARD && "forwarding" in pendingCleanup

@Composable
private fun LanPolicyCard(
    snapshot: KsuDaemonSnapshot,
    mode: KsuLanMode,
    online: Boolean,
    editable: Boolean,
    onChange: (Boolean?) -> Unit,
) {
    val explicit = mode == KsuLanMode.EXPLICIT
    val lan = snapshot.lan
    val policy = lan?.policy(mode)
    val desired = policy?.enabled ?: (explicit && snapshot.allowLan)
    val withdrawing = snapshot.awaitingWithdrawal(mode)
    val applying = "lan_update" in snapshot.pendingCleanup
    val supported = explicit || snapshot.desiredMode == KsuProxyMode.TPROXY
    val canToggle = editable && (supported || desired)
    val colors = MaterialTheme.meowzAndroid
    val tag = if (explicit) "ksu_lan_explicit" else "ksu_lan_forward"

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(desired, enabled = canToggle, role = Role.Switch, onValueChange = onChange)
                .testTag(tag),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(mode.title()), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Switch(checked = desired, enabled = canToggle, onCheckedChange = null)
        }
        Text(
            if (explicit) stringResource(R.string.ksu_lan_explicit_intro, lan?.configuredMixedPort ?: snapshot.mixedPort)
            else stringResource(R.string.ksu_lan_forward_intro),
            style = MaterialTheme.typography.bodySmall,
            color = colors.mutedText,
        )
        val notice = when {
            !online || applying -> R.string.ksu_lan_missing_receipt
            withdrawing -> R.string.ksu_cleanup_pending
            lan == null -> R.string.ksu_lan_upgrade
            !supported -> R.string.ksu_lan_deny_mode
            explicit && desired && policy?.interfaces.isNullOrEmpty() -> R.string.ksu_lan_legacy
            else -> null
        }
        notice?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = colors.warning) }
        if (policy != null && lan != null) {
            // Include lingering active receipts even when their desired entry was removed.
            val byName = lan.interfaces.associateBy { it.name }
            val selected = policy.interfaces.associateBy { it.name }
            val active = lan.interfaces.filter { if (explicit) it.listening.isNotEmpty() else it.forwarding }
            for (name in selected.keys + active.map { it.name }) {
                val device = byName[name]
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.border)
                LanInterfaceLabel(name, device)
                selected[name]?.let { item ->
                    Text(
                        if (item.sources.isEmpty()) stringResource(R.string.ksu_lan_source_direct)
                        else stringResource(R.string.ksu_lan_source_summary, item.sources.joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedText,
                    )
                }
                if (online && !withdrawing && !applying) LanReceipt(device, mode, desired && name in selected, snapshot.mixedPort)
            }
            if (supported) {
                TextButton(
                    enabled = editable,
                    onClick = { onChange(null) },
                    modifier = Modifier.testTag("${tag}_edit"),
                ) {
                    Text(stringResource(if (selected.isEmpty()) R.string.ksu_lan_choose else R.string.ksu_lan_edit))
                }
            }
        }
    }
}

@Composable
private fun LanInterfaceLabel(name: String, device: KsuLanInterface?) {
    val label = stringResource(device?.kindLabel() ?: R.string.ksu_lan_if_other)
    Text(stringResource(R.string.ksu_lan_interface, label, name), style = MaterialTheme.typography.bodyMedium)
    if (device != null && device.addresses.isNotEmpty()) {
        Text(
            device.addresses.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.meowzAndroid.mutedText,
        )
    }
}

@Composable
private fun LanReceipt(device: KsuLanInterface?, mode: KsuLanMode, desired: Boolean, actualPort: Int) {
    val colors = MaterialTheme.meowzAndroid
    val active = when {
        mode == KsuLanMode.EXPLICIT && !device?.listening.isNullOrEmpty() -> {
            val endpoints = device?.listening.orEmpty().joinToString(", ") { ip ->
                if (':' in ip) "[$ip]:$actualPort" else "$ip:$actualPort"
            }
            stringResource(R.string.ksu_lan_actual_listen, endpoints)
        }
        mode == KsuLanMode.FORWARD && device?.forwarding == true -> stringResource(R.string.ksu_lan_actual_forward)
        else -> null
    }
    if (active != null) {
        Text(active, style = MaterialTheme.typography.bodySmall, color = if (desired) colors.connected else colors.warning)
    }
    val note = when {
        !desired -> if (active == null) R.string.ksu_lan_inactive else R.string.ksu_lan_pending
        device == null -> R.string.ksu_lan_unavailable
        else -> ksuLanErrorRes(device.errorFor(mode)) ?: if (active == null) R.string.ksu_lan_pending else null
    }
    if (note != null) {
        Text(
            stringResource(note),
            style = MaterialTheme.typography.bodySmall,
            color = if (desired || active != null) colors.warning else colors.mutedText,
        )
    }
}

@Composable
private fun LanPolicyDialog(
    draft: KsuLanEditor,
    interfaces: List<KsuLanInterface>,
    enabled: Boolean,
    saving: Boolean,
    failure: Int?,
    change: (KsuLanEditor) -> Unit,
    cancel: () -> Unit,
    save: (KsuLanPolicy) -> Unit,
) {
    val colors = MaterialTheme.meowzAndroid
    val available = interfaces.associateBy { it.name }
    val names = (draft.selected.keys + available.keys).sorted()
    var custom by remember { mutableStateOf("") }
    val customName = custom.trim()
    val validName = ksuValidInterfaceName(customName) && customName !in names
    val candidate = draft.candidate()
    val enabling = draft.enable && draft.base.lan?.policy(draft.mode)?.enabled != true
    val staleMode = draft.mode == KsuLanMode.FORWARD && draft.base.desiredMode != KsuProxyMode.TPROXY
    AlertDialog(
        onDismissRequest = { if (!saving) cancel() },
        title = { Text(stringResource(draft.mode.title())) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(
                        if (draft.mode == KsuLanMode.EXPLICIT) R.string.ksu_lan_explicit_warning
                        else R.string.ksu_lan_forward_warning,
                    ),
                    color = colors.warning,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(stringResource(R.string.ksu_lan_source_help), style = MaterialTheme.typography.bodySmall)
                if (names.isEmpty()) Text(stringResource(R.string.ksu_lan_no_devices))
                for (name in names) {
                    androidx.compose.runtime.key(name) {
                        val selected = draft.selected[name]
                        LanSelectionRow(
                            name = name,
                            mode = draft.mode,
                            device = available[name],
                            enabled = enabled,
                            sources = selected,
                            update = { text -> change(draft.edit(name, text)) },
                        )
                    }
                }
                HorizontalDivider(color = colors.border)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { custom = it },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.ksu_lan_custom)) },
                        modifier = Modifier.weight(1f).testTag("ksu_lan_custom"),
                        singleLine = true,
                        isError = customName.isNotEmpty() && !validName,
                    )
                    TextButton(
                        enabled = enabled && validName,
                        onClick = {
                            change(draft.edit(customName, ""))
                            custom = ""
                        },
                    ) {
                        Text(stringResource(R.string.ksu_lan_add))
                    }
                }
                if (customName.isNotEmpty() && !validName) {
                    Text(stringResource(R.string.ksu_lan_custom_invalid), color = MaterialTheme.colorScheme.error)
                }
                Text(
                    stringResource(R.string.ksu_lan_selected, draft.selected.size),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (draft.enable && draft.selected.isEmpty()) {
                    Text(stringResource(R.string.ksu_lan_needs_selection), color = colors.warning)
                }
                if (staleMode) Text(stringResource(R.string.ksu_lan_deny_mode), color = colors.warning)
                failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled && candidate != null && !staleMode && customName.isEmpty(),
                onClick = { candidate?.let(save) },
                modifier = Modifier.testTag("ksu_lan_save"),
            ) {
                Text(stringResource(if (enabling) R.string.ksu_lan_enable else R.string.ksu_lan_apply))
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = cancel) { Text(stringResource(R.string.ksu_lan_cancel)) }
        },
    )
}

@Composable
private fun LanSelectionRow(
    name: String,
    mode: KsuLanMode,
    device: KsuLanInterface?,
    enabled: Boolean,
    sources: String?,
    update: (String?) -> Unit,
) {
    val selected = sources != null
    val unsupported = device?.kind == "mobile" ||
        device?.errorFor(mode) == "unsupported_interface" || !ksuValidInterfaceName(name)
    val canToggle = enabled && (!unsupported || selected)
    HorizontalDivider(color = MaterialTheme.meowzAndroid.border)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = selected,
            role = Role.Checkbox,
            enabled = canToggle,
            onValueChange = { update(if (it) "" else null) },
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = selected, onCheckedChange = null, enabled = canToggle)
        Column(Modifier.weight(1f)) {
            LanInterfaceLabel(name, device)
            val reason = when {
                unsupported -> R.string.ksu_lan_bad_interface
                device == null || device.index == 0 -> R.string.ksu_lan_unavailable
                device.addresses.isEmpty() -> R.string.ksu_lan_no_address
                else -> null
            }
            reason?.let {
                Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.meowzAndroid.warning)
            }
        }
    }
    if (sources != null) {
        val normalized = ksuParseSources(sources)
        OutlinedTextField(
            value = sources,
            onValueChange = update,
            enabled = enabled,
            label = { Text(stringResource(R.string.ksu_lan_source)) },
            modifier = Modifier.fillMaxWidth(),
            isError = normalized == null,
            supportingText = {
                Text(
                    when {
                        normalized == null -> stringResource(R.string.ksu_lan_source_invalid)
                        normalized.isEmpty() -> stringResource(R.string.ksu_lan_source_direct)
                        else -> stringResource(R.string.ksu_lan_source_summary, normalized.joinToString(", "))
                    },
                )
            },
        )
    }
}
