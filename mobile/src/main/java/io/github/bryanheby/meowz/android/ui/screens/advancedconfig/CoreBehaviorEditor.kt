package io.github.bryanheby.meowz.android.ui.screens.advancedconfig

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.preference.CoreBehaviorOverride
import io.github.bryanheby.meowz.android.preference.FindProcessOverride
import io.github.bryanheby.meowz.android.preference.LogLevelOverride
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.SectionHeader
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.Choice
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.OverrideForm
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.OverrideProfilePreview
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.OverrideSection

internal enum class AdvancedOverridePage(val title: Int, val unavailableReason: Int? = null) {
    INDEX(R.string.advanced_title),
    CORE(R.string.advanced_core_title),
    HOSTS(R.string.advanced_dns_hosts),
    FAKE_IP(R.string.advanced_fake_ip_filter),
    NAMESERVER_POLICY(R.string.advanced_nameserver_policy),
    DNS_IPV6(R.string.advanced_dns_ipv6),
    DNS_FALLBACK(R.string.advanced_dns_fallback),
    DNS_BOOTSTRAP(R.string.advanced_dns_bootstrap),
    DNS(R.string.override_dns, R.string.advanced_dns_unavailable),
    LISTENERS(R.string.advanced_listeners),
    CONTROLLER(R.string.advanced_controller, R.string.advanced_controller_unavailable),
    ROUTING(R.string.advanced_routing, R.string.advanced_routing_unavailable),
    SNIFFER(R.string.advanced_sniffer, R.string.advanced_sniffer_unavailable),
    DATA(R.string.advanced_data, R.string.advanced_data_unavailable),
}

@Composable
internal fun AdvancedOverrideFields(
    page: AdvancedOverridePage,
    form: OverrideForm,
    profile: OverrideProfilePreview?,
    global: Boolean,
    onNavigate: (AdvancedOverridePage) -> Unit,
    onEdit: (CoreBehaviorOverride) -> Unit,
    onSave: () -> Unit,
    routeModeEditor: (@Composable () -> Unit)? = null,
) {
    when (page) {
        AdvancedOverridePage.INDEX -> GlassCard {
            for (child in AdvancedOverridePage.entries.drop(1)) {
                TextButton(
                    onClick = { onNavigate(child) }, modifier = Modifier.fillMaxWidth()
                        .testTag("advanced_override_${child.name.lowercase()}"),
                ) {
                    Text(stringResource(child.title))
                }
            }
        }
        AdvancedOverridePage.CORE -> CoreBehaviorEditor(form, profile, global, onEdit, onSave)
        AdvancedOverridePage.ROUTING -> if (routeModeEditor != null) routeModeEditor() else Unavailable(page)
        else -> Unavailable(page)
    }
}

@Composable
internal fun DnsIpv6Editor(form: OverrideForm, global: Boolean, onEdit: (Boolean?) -> Unit, onSave: () -> Unit) {
    val value = form.draft.dnsIpv6
    val inherit = if (global) R.string.override_follow_profile else R.string.override_inherit_global
    Text(stringResource(R.string.advanced_next_start), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.advanced_dns_ipv6_detail), style = MaterialTheme.typography.bodySmall)
    BooleanSetting(R.string.advanced_dns_ipv6, value, inherit, !form.saving, onEdit)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Button(onClick = onSave, enabled = form.canSave(OverrideSection.DNS_IPV6)) {
            Text(stringResource(R.string.common_save))
        }
    }
}

@Composable
private fun Unavailable(page: AdvancedOverridePage) {
    GlassCard {
        Text(stringResource(R.string.settings_version_unavailable), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(requireNotNull(page.unavailableReason)), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun CoreBehaviorEditor(
    form: OverrideForm,
    profile: OverrideProfilePreview?,
    global: Boolean,
    onEdit: (CoreBehaviorOverride) -> Unit,
    onSave: () -> Unit,
) {
    val draft = form.draft.coreBehavior
    val enabled = !form.saving
    val inherit = if (global) R.string.override_follow_profile else R.string.override_inherit_global
    val ownerAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    val scoped = when {
        !global -> draft.withInherited(form.global.coreBehavior)
        profile == null -> draft
        else -> profile.override?.coreBehavior?.withInherited(draft)
    }
    val effective = scoped?.withInherited(profile?.profileValues?.coreBehavior ?: CoreBehaviorOverride())
    Text(stringResource(R.string.advanced_next_start), style = MaterialTheme.typography.bodySmall)

    BooleanSetting(R.string.advanced_unified_delay, draft.unifiedDelay, inherit, enabled) {
        onEdit(draft.copy(unifiedDelay = it))
    }
    BooleanSetting(R.string.advanced_tcp_concurrent, draft.tcpConcurrent, inherit, enabled) {
        onEdit(draft.copy(tcpConcurrent = it))
    }
    SectionHeader(stringResource(R.string.advanced_find_process))
    GlassCard {
        Text(
            stringResource(if (ownerAvailable) R.string.advanced_process_detail else R.string.advanced_process_sdk),
            style = MaterialTheme.typography.bodySmall,
        )
        val canPickOwner = enabled && ownerAvailable
        Column(Modifier.selectableGroup()) {
            Choice(inherit, draft.findProcessMode == null, canPickOwner) { onEdit(draft.copy(findProcessMode = null)) }
            Choice(R.string.advanced_off, draft.findProcessMode == FindProcessOverride.OFF, canPickOwner) {
                onEdit(draft.copy(findProcessMode = FindProcessOverride.OFF))
            }
            Choice(R.string.advanced_process_always, draft.findProcessMode == FindProcessOverride.ALWAYS, canPickOwner) {
                onEdit(draft.copy(findProcessMode = FindProcessOverride.ALWAYS))
            }
            Choice(R.string.advanced_process_strict, selected = false, enabled = false) {}
        }
        if (ownerAvailable) {
            Text(stringResource(R.string.advanced_process_strict_unavailable), style = MaterialTheme.typography.bodySmall)
        }
    }

    SectionHeader(stringResource(R.string.advanced_log_level))
    GlassCard {
        Text(stringResource(R.string.advanced_log_level_detail), style = MaterialTheme.typography.bodySmall)
        Column(Modifier.selectableGroup()) {
            Choice(inherit, draft.logLevel == null, enabled) { onEdit(draft.copy(logLevel = null)) }
            for (level in LogLevelOverride.entries) {
                Choice(logLevelLabel(level), draft.logLevel == level, enabled) { onEdit(draft.copy(logLevel = level)) }
            }
        }
    }

    SectionHeader(stringResource(R.string.override_preview))
    GlassCard {
        if (global) profile?.let { Text(it.name, style = MaterialTheme.typography.titleSmall) }
        PreviewValue(R.string.advanced_unified_delay, booleanLabel(effective?.unifiedDelay))
        PreviewValue(R.string.advanced_tcp_concurrent, booleanLabel(effective?.tcpConcurrent))
        val process = when {
            !ownerAvailable -> R.string.settings_version_unavailable
            effective?.findProcessMode == FindProcessOverride.OFF -> R.string.advanced_off
            effective?.findProcessMode == FindProcessOverride.ALWAYS -> R.string.advanced_process_always
            else -> R.string.advanced_preview_unavailable
        }
        PreviewValue(R.string.advanced_find_process, process)
        PreviewValue(R.string.advanced_log_level, logLevelLabel(effective?.logLevel))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { onEdit(CoreBehaviorOverride()) }, enabled = enabled && draft != CoreBehaviorOverride()) {
            Text(stringResource(R.string.override_reset))
        }
        Button(onClick = onSave, enabled = form.canSave(OverrideSection.CORE)) {
            Text(stringResource(R.string.common_save))
        }
    }
}

@Composable
private fun BooleanSetting(title: Int, value: Boolean?, inherit: Int, enabled: Boolean, onEdit: (Boolean?) -> Unit) {
    SectionHeader(stringResource(title))
    GlassCard {
        Column(Modifier.selectableGroup()) {
            Choice(inherit, value == null, enabled) { onEdit(null) }
            Choice(R.string.advanced_on, value == true, enabled) { onEdit(true) }
            Choice(R.string.advanced_off, value == false, enabled) { onEdit(false) }
        }
    }
}

private fun logLevelLabel(value: LogLevelOverride?): Int = when (value) {
    LogLevelOverride.DEBUG -> R.string.advanced_log_debug
    LogLevelOverride.INFO -> R.string.advanced_log_info
    LogLevelOverride.WARNING -> R.string.advanced_log_warning
    LogLevelOverride.ERROR -> R.string.advanced_log_error
    LogLevelOverride.SILENT -> R.string.advanced_log_silent
    null -> R.string.advanced_preview_unavailable
}

private fun booleanLabel(value: Boolean?): Int = when (value) {
    true -> R.string.advanced_on
    false -> R.string.advanced_off
    null -> R.string.advanced_preview_unavailable
}

@Composable
private fun PreviewValue(title: Int, value: Int) {
    Text(
        stringResource(R.string.advanced_preview_value, stringResource(title), stringResource(value)),
        style = MaterialTheme.typography.bodySmall,
    )
}
