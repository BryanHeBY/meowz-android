package io.github.bryanheby.meowz.android.ui.screens.overrideconfig

import android.system.OsConstants
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.MixedListenerStatus
import io.github.bryanheby.meowz.android.ui.components.GlassCard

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
    GlassCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(if (supported) R.string.override_next_connection else R.string.mixed_backend_unavailable),
                style = MaterialTheme.typography.bodySmall)
            Choice(
                if (global) R.string.override_follow_profile else R.string.override_inherit_global,
                choice == MixedPortChoice.Inherit, editable,
            ) { choice = MixedPortChoice.Inherit; onEdit(null) }
            Choice(R.string.mixed_custom_port, choice == MixedPortChoice.Custom, editable) {
                choice = MixedPortChoice.Custom
                entered?.let(onEdit)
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
                    enabled = editable,
                    label = { Text(stringResource(R.string.mixed_custom_port)) },
                    placeholder = { Text("7895") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = portText.isNotEmpty() && entered == null,
                    supportingText = { Text(stringResource(R.string.mixed_port_range)) },
                )
            }
            Choice(R.string.mixed_turn_off, choice == MixedPortChoice.Disabled, editable) {
                choice = MixedPortChoice.Disabled
                onEdit(0)
            }
            if (proposed != null) {
                val label = if (proposed == 0) stringResource(R.string.mixed_disabled)
                    else proposed.toString()
                Text(stringResource(R.string.mixed_configured, label, stringResource(source)))
            }
            Text(stringResource(R.string.mixed_profile_policy), style = MaterialTheme.typography.bodySmall)
            Button(onClick = onSave, enabled = supported && form.canSave(OverrideSection.MIXED) &&
                (choice != MixedPortChoice.Custom || entered != null)) {
                Text(stringResource(R.string.common_save))
            }
        }
    }
    MixedListenerCard(status)
}

@Composable
internal fun MixedListenerCard(status: MixedListenerStatus?, onOpen: (() -> Unit)? = null) {
    val endpoint = status?.endpoint
    val label = when (status?.state) {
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
    GlassCard {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.advanced_listeners), style = MaterialTheme.typography.titleMedium)
            Text(label, color = if (status?.state == "failed") MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant)
            if (onOpen != null) {
                TextButton(onClick = onOpen) { Text(stringResource(R.string.mixed_edit_or_disable)) }
            }
        }
    }
}
