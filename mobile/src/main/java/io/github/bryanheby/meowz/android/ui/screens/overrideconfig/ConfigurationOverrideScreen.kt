package io.github.bryanheby.meowz.android.ui.screens.overrideconfig

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.preference.AppQuicOverride
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.Ipv6Override
import io.github.bryanheby.meowz.android.ui.BackButton
import io.github.bryanheby.meowz.android.ui.FlavorUiHooks
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.MeowzAndroidScaffold
import io.github.bryanheby.meowz.android.ui.components.SettingsScrollColumn
import io.github.bryanheby.meowz.android.ui.components.SectionHeader
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.AdvancedOverrideFields
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.AdvancedOverridePage
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.DnsHostsEditor
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.FakeIpFilterEditor
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.DnsBootstrapEditor
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.DnsFallbackEditor
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.DnsIpv6Editor
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.NameserverPolicyEditor
import io.github.bryanheby.meowz.android.ui.screens.advancedconfig.AdvancedRouteModeEditor
import io.github.bryanheby.meowz.android.ui.screens.home.HomeViewModel

internal const val CONFIGURATION_OVERRIDE_TAG = "configuration_override"
internal const val PROFILE_OVERRIDE_TAG = "profile_configuration_override"

@Composable
internal fun ConfigurationOverrideRoute(
    routeModeOwner: HomeViewModel,
    snackbarHost: SnackbarHostState,
    onBack: () -> Unit,
    openListeners: Boolean = false,
) {
    val viewModel: ConfigurationOverrideViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val (form, profile) = state
    val dnsStatus by viewModel.dnsStatus.collectAsStateWithLifecycle()
    val saving = form?.saving == true
    val global = viewModel.profileId == null
    var advanced by rememberSaveable {
        mutableStateOf(if (openListeners) AdvancedOverridePage.LISTENERS else null)
    }
    val runtime by AppGraph.runtime.lifecycle.collectAsStateWithLifecycle()
    val goBack = {
        if (!saving) {
            when (advanced) {
                null -> onBack()
                AdvancedOverridePage.INDEX -> advanced = null
                AdvancedOverridePage.LISTENERS -> if (openListeners) onBack() else advanced = AdvancedOverridePage.INDEX
                else -> advanced = AdvancedOverridePage.INDEX
            }
        }
    }

    val saved = stringResource(R.string.override_saved)
    val dnsSaved = stringResource(R.string.override_dns_saved)
    val geoIpUnavailable = stringResource(R.string.advanced_dns_fallback_geoip_unavailable)
    val failed = stringResource(R.string.override_failed)
    val dnsFailed = stringResource(R.string.settings_builtin_dns_failed)
    LaunchedEffect(viewModel) {
        viewModel.events.collect {
            val message = when (it) {
                OverrideEvent.Saved -> saved
                OverrideEvent.DnsSaved -> dnsSaved
                OverrideEvent.SaveFailed -> failed
                OverrideEvent.GeoIpUnavailable -> geoIpUnavailable
                is OverrideEvent.DnsFailed -> String.format(dnsFailed, it.issue.message)
            }
            snackbarHost.showSnackbar(message)
        }
    }
    BackHandler(enabled = saving || advanced != null, onBack = goBack)
    MeowzAndroidScaffold(
        title = stringResource(advanced?.title ?: R.string.override_title),
        navigationIcon = { BackButton(goBack) },
    ) { padding ->
        val scroll = key(advanced) { rememberScrollState() }
        SettingsScrollColumn(
            insets = padding,
            modifier = Modifier.testTag("configuration_override_form"),
            scroll = scroll,
            bottomSpacing = 24.dp,
        ) {
            val scope = when {
                global -> R.string.override_global
                profile?.subscription == true -> R.string.override_subscription
                else -> R.string.override_profile
            }
            SectionHeader(stringResource(scope))
            if (!global) profile?.let { Text(it.name, style = MaterialTheme.typography.titleMedium) }
            if (!global && profile == null && form != null) {
                Text(stringResource(R.string.override_profile_unavailable))
            } else if (form != null) {
                val page = advanced
                if (page == null) {
                    DnsInterceptionFields(form.draft, global, !saving, viewModel::edit)
                    form.draftDns?.let {
                        DnsOverrideFields(it, form, profile, dnsStatus, viewModel::editDns) { viewModel.saveDns(profile?.id) }
                    }
                    OverrideFields(form, profile, global, viewModel::edit) { viewModel.save(OverrideSection.MAIN) }
                    TextButton(
                        onClick = { advanced = AdvancedOverridePage.INDEX }, enabled = !saving,
                        modifier = Modifier.testTag("open_advanced_override"),
                    ) {
                        Text(stringResource(R.string.advanced_title))
                    }
                } else if (page == AdvancedOverridePage.HOSTS) {
                    DnsHostsEditor(form, global,
                        onEdit = { viewModel.edit(form.draft.copy(dnsHosts = it)) },
                        onSave = { viewModel.save(OverrideSection.HOSTS) },
                    )
                } else if (page == AdvancedOverridePage.FAKE_IP) {
                    FakeIpFilterEditor(form, global,
                        onEdit = { viewModel.edit(form.draft.copy(fakeIpFilter = it)) },
                        onSave = { viewModel.save(OverrideSection.FAKE_IP) },
                    )
                } else if (page == AdvancedOverridePage.NAMESERVER_POLICY) {
                    NameserverPolicyEditor(form, global,
                        onEdit = { viewModel.edit(form.draft.copy(nameserverPolicy = it)) },
                        onSave = { viewModel.save(OverrideSection.NAMESERVER_POLICY) },
                    )
                } else if (page == AdvancedOverridePage.DNS_IPV6) {
                    DnsIpv6Editor(form, global,
                        onEdit = { viewModel.edit(form.draft.copy(dnsIpv6 = it)) },
                        onSave = { viewModel.save(OverrideSection.DNS_IPV6) },
                    )
                } else if (page == AdvancedOverridePage.DNS_FALLBACK) {
                    DnsFallbackEditor(form, global,
                        onEdit = { viewModel.edit(form.draft.copy(dnsFallback = it)) },
                        onSave = { viewModel.save(OverrideSection.DNS_FALLBACK) },
                    )
                } else if (page == AdvancedOverridePage.DNS_BOOTSTRAP) {
                    DnsBootstrapEditor(form, global,
                        onEdit = { viewModel.edit(form.draft.copy(dnsBootstrap = it)) },
                        onSave = { viewModel.save(OverrideSection.DNS_BOOTSTRAP) },
                    )
                } else if (page == AdvancedOverridePage.LISTENERS) {
                    val ksuSnapshot = AppGraph.backend.ksuControl?.snapshot?.collectAsStateWithLifecycle()?.value
                    MixedListenerEditor(
                        form, profile, global, runtime.mixedListener,
                        supported = AppGraph.backend.mixedListenerSettingsSupported,
                        legacyPort = ksuSnapshot?.legacyMixedPort,
                        onEdit = { viewModel.edit(form.draft.copy(mixedPort = it)) },
                        onSave = { viewModel.save(OverrideSection.MIXED) },
                    )
                    if (global) FlavorUiHooks.MixedListenerHostSettings()
                } else {
                    AdvancedOverrideFields(
                        page, form, profile, global, { advanced = it },
                        onEdit = { viewModel.edit(form.draft.copy(coreBehavior = it)) },
                        onSave = { viewModel.save(OverrideSection.CORE) },
                        routeModeEditor = if (global) {
                            { AdvancedRouteModeEditor(routeModeOwner, snackbarHost) }
                        } else null,
                    )
                }
            }
        }
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun OverrideFields(
    form: OverrideForm,
    profile: OverrideProfilePreview?,
    global: Boolean,
    onEdit: (ConfigurationOverride) -> Unit,
    onSave: () -> Unit,
) {
    val draft = form.draft
    val effective = when {
        !global -> draft.withInherited(form.global)
        profile == null -> draft
        else -> profile.override?.withInherited(draft)
    }
    val enabled = !form.saving
    val inherit = if (global) R.string.override_follow_profile else R.string.override_inherit_global
    Text(stringResource(R.string.override_next_connection), style = MaterialTheme.typography.bodySmall)

    SectionHeader(stringResource(R.string.override_ipv6))
    GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.selectableGroup()) {
            Choice(inherit, draft.ipv6 == Ipv6Override.INHERIT, enabled) { onEdit(draft.copy(ipv6 = Ipv6Override.INHERIT)) }
            Choice(R.string.override_force_on, draft.ipv6 == Ipv6Override.FORCE_ON, enabled, Modifier.testTag("override_ipv6_force_on")) { onEdit(draft.copy(ipv6 = Ipv6Override.FORCE_ON)) }
            Choice(R.string.override_force_off, draft.ipv6 == Ipv6Override.FORCE_OFF, enabled, Modifier.testTag("override_ipv6_force_off")) { onEdit(draft.copy(ipv6 = Ipv6Override.FORCE_OFF)) }
        }
    }

    SectionHeader(stringResource(R.string.override_quic))
    GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.override_quic_limit), style = MaterialTheme.typography.bodySmall)
        Column(Modifier.selectableGroup()) {
            val noOverride = if (global) R.string.override_quic_no_override else R.string.override_inherit_global
            Choice(noOverride, draft.appQuic == AppQuicOverride.INHERIT, enabled) { onEdit(draft.copy(appQuic = AppQuicOverride.INHERIT)) }
            Choice(R.string.override_quic_block, draft.appQuic == AppQuicOverride.BLOCK_UDP_443, enabled) { onEdit(draft.copy(appQuic = AppQuicOverride.BLOCK_UDP_443)) }
            if (!global) {
                Choice(R.string.override_quic_allow, draft.appQuic == AppQuicOverride.DO_NOT_BLOCK, enabled) { onEdit(draft.copy(appQuic = AppQuicOverride.DO_NOT_BLOCK)) }
            }
        }
    }

    SectionHeader(stringResource(R.string.override_preview))
    GlassCard {
        if (global) profile?.let { Text(it.name, style = MaterialTheme.typography.titleSmall) }
        effective?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.override_dns_hijack),
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodySmall,
                )
                val status = if (it.interceptsPlainDns) R.string.override_dns_hijack_on else R.string.override_dns_hijack_off
                Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
            }
        }
        val ipv6 = when (effective?.ipv6) {
            null -> R.string.override_failed
            Ipv6Override.FORCE_ON -> R.string.override_ipv6_on
            Ipv6Override.FORCE_OFF -> R.string.override_ipv6_off
            Ipv6Override.INHERIT -> when {
                profile == null -> R.string.override_follow_profile
                profile.profileValues == null -> R.string.override_ipv6_unavailable
                profile.profileValues.ipv6 == true -> R.string.override_ipv6_on
                profile.profileValues.ipv6 == false -> R.string.override_ipv6_off
                else -> R.string.override_ipv6_default
            }
        }
        Text(stringResource(ipv6), style = MaterialTheme.typography.bodySmall)
        effective?.let {
            val quic = if (it.blocksAppUdp443) R.string.override_quic_block else R.string.override_quic_allow
            Text(stringResource(quic), style = MaterialTheme.typography.bodySmall)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(
            onClick = { onEdit(draft.copy(ipv6 = Ipv6Override.INHERIT, appQuic = AppQuicOverride.INHERIT, dnsHijacking = null)) },
            enabled = enabled && (draft.ipv6 != Ipv6Override.INHERIT || draft.appQuic != AppQuicOverride.INHERIT || draft.dnsHijacking != null),
        ) { Text(stringResource(R.string.override_reset)) }
        Button(onClick = onSave, enabled = form.canSave(OverrideSection.MAIN), modifier = Modifier.testTag("save_configuration_override")) {
            Text(stringResource(R.string.common_save))
        }
    }
}

@Composable
private fun DnsInterceptionFields(
    draft: ConfigurationOverride,
    global: Boolean,
    enabled: Boolean,
    onEdit: (ConfigurationOverride) -> Unit,
) {
    var showHelp by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.override_dns_hijack)
    Row(
        Modifier.fillMaxWidth().testTag("override_dns_hijack_heading"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionHeader(
            title,
            modifier = Modifier.weight(1f, fill = false),
        )
        IconButton(
            onClick = { showHelp = true },
            modifier = Modifier.testTag("override_dns_hijack_help"),
        ) {
            Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.override_dns_hijack_help))
        }
        if (global) {
            Switch(
                checked = draft.interceptsPlainDns,
                onCheckedChange = { onEdit(draft.copy(dnsHijacking = it)) },
                enabled = enabled,
                modifier = Modifier.testTag("override_dns_hijack_switch").semantics {
                    contentDescription = title
                },
            )
        }
    }
    if (!global) GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.selectableGroup()) {
            val selected = selectedDnsInterceptionChoice(draft.dnsHijacking)
            for (choice in DnsInterceptionChoice.entries) {
                val (label, tag) = when (choice) {
                    DnsInterceptionChoice.Inherit -> R.string.override_inherit_global to "override_dns_hijack_default"
                    DnsInterceptionChoice.On -> R.string.override_dns_hijack_on to "override_dns_hijack_on"
                    DnsInterceptionChoice.Off -> R.string.override_dns_hijack_off to "override_dns_hijack_off"
                }
                Choice(label, choice == selected, enabled, Modifier.testTag(tag)) {
                    if (choice != selected) onEdit(draft.copy(dnsHijacking = choice.overrideValue))
                }
            }
        }
    }
    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text(stringResource(R.string.override_dns_hijack)) },
            text = {
                Text(
                    stringResource(R.string.override_dns_hijack_detail),
                    modifier = Modifier.testTag("override_dns_hijack_detail"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { showHelp = false },
                    modifier = Modifier.testTag("override_dns_hijack_help_close"),
                ) { Text(stringResource(R.string.common_close)) }
            },
        )
    }
}

@Composable
internal fun Choice(
    label: Int,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}
