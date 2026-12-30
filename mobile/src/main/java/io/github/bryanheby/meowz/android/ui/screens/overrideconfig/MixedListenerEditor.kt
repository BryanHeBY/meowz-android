package io.github.bryanheby.meowz.android.ui.screens.overrideconfig

import android.system.OsConstants
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.MixedListenerStatus
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.SectionHeader

private enum class MixedPortChoice { Inherit, Custom, Disabled }

@Composable
internal fun MixedListenerEditor(
    form: OverrideForm,
    profile: OverrideProfilePreview?,
    global: Boolean,
    status: MixedListenerStatus?,
    supported: Boolean,
    legacyPort: Int?,
    onEdit: (Int?) -> Unit,
    onSave: () -> Unit,
) {
    val savedChoice = when (form.draft.mixedPort) {
        null -> MixedPortChoice.Inherit
        0 -> MixedPortChoice.Disabled
        else -> MixedPortChoice.Custom
    }
    var choice by rememberSaveable { mutableStateOf(savedChoice) }
    var portText by rememberSaveable {
        mutableStateOf(form.draft.mixedPort?.takeIf { it != 0 }?.toString().orEmpty())
    }
    val entered = portText.toIntOrNull()?.takeIf { it in 1..65535 }
    val editable = supported && !form.saving
    val configured = if (global) profile?.override?.mixedPort ?: form.draft.mixedPort
        else form.draft.mixedPort ?: form.global.mixedPort
    val source = when {
        global && profile?.override?.mixedPort != null -> R.string.mixed_source_subscription_override
        !global && form.draft.mixedPort != null -> R.string.mixed_source_subscription_override
        configured != null -> R.string.mixed_source_global_override
        legacyPort != null -> R.string.mixed_source_legacy_ksu
        profile?.profileValues?.mixedPort != null -> R.string.override_follow_profile
        else -> R.string.mixed_source_default
    }
    val proposed = if (choice == MixedPortChoice.Custom && entered == null) null
        else configured ?: legacyPort ?: profile?.profileValues?.takeIf { it.mixedPortAvailable }?.let { it.mixedPort ?: 7895 }
    SectionHeader(stringResource(R.string.advanced_listeners))
    GlassCard(modifier = Modifier.fillMaxWidth().testTag("mixed_listener_settings")) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = listenerStatusText(status),
                color = if (status?.state == "failed") MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(stringResource(if (supported) R.string.override_next_connection else R.string.mixed_backend_unavailable),
                style = MaterialTheme.typography.bodySmall)
            Column(Modifier.selectableGroup()) {
                Choice(
                    if (global) R.string.override_follow_profile else R.string.override_inherit_global,
                    choice == MixedPortChoice.Inherit, editable,
                ) {
                    choice = MixedPortChoice.Inherit
                    onEdit(null)
                }
                Choice(R.string.mixed_custom_port, choice == MixedPortChoice.Custom, editable) {
                    choice = MixedPortChoice.Custom
                    entered?.let(onEdit)
                }
                Choice(R.string.mixed_turn_off, choice == MixedPortChoice.Disabled, editable) {
                    choice = MixedPortChoice.Disabled
                    onEdit(0)
                }
            }
            if (choice == MixedPortChoice.Custom) {
                OutlinedTextField(
                    portText,
                    onValueChange = {
                        if (it.length <= 5 && it.all { c -> c in '0'..'9' }) {
                            portText = it
                            it.toIntOrNull()?.takeIf { port -> port in 1..65535 }?.let(onEdit)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = editable,
                    label = { Text(stringResource(R.string.mixed_custom_port)) },
                    placeholder = { Text("7895") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = portText.isNotEmpty() && entered == null,
                    supportingText = { Text(stringResource(R.string.mixed_port_range)) },
                )
            }
            if (proposed != null) {
                val label = if (proposed == 0) stringResource(R.string.mixed_disabled)
                    else proposed.toString()
                Text(stringResource(R.string.mixed_configured, label, stringResource(source)))
            }
            Text(stringResource(R.string.mixed_profile_policy), style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = onSave,
                enabled = supported && form.canSave(OverrideSection.MIXED) &&
                    (choice != MixedPortChoice.Custom || entered != null),
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(R.string.common_save))
            }
        }
    }
}

@Composable
private fun listenerStatusText(status: MixedListenerStatus?): String {
    val endpoint = status?.endpoint
    return when (status?.state) {
        "disabled" -> stringResource(R.string.mixed_disabled)
        "inactive" -> stringResource(R.string.mixed_inactive)
        "starting" -> stringResource(R.string.mixed_starting)
        "listening" -> endpoint?.let { stringResource(R.string.mixed_listening, it) }
        "failed" -> when {
            endpoint == null -> stringResource(R.string.mixed_failed)
            status.stage == "bind" && status.errno == OsConstants.EADDRINUSE ->
                stringResource(R.string.mixed_address_in_use, endpoint)
            else -> stringResource(R.string.mixed_endpoint_failed, endpoint)
        }
        else -> null
    } ?: stringResource(R.string.mixed_unconfirmed)
}
