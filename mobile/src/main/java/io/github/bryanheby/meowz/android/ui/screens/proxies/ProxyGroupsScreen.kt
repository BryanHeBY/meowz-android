package io.github.bryanheby.meowz.android.ui.screens.proxies

import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.math.roundToInt
import kotlin.math.sqrt
import androidx.compose.ui.graphics.luminance
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.bg.BaseService
import io.github.bryanheby.meowz.android.ui.components.DelayBadge
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid

/**
 * The Proxy Groups tab, after meow-ios's: one expandable card per group. A
 * tap on a node selects it; a long press opens its detail page
 * ([onOpenNode], with the group's test URL).
 */
@Composable
fun ProxyGroupsScreen(
    state: ProxyGroupsUiState,
    contentPadding: PaddingValues,
    onToggleExpanded: (String) -> Unit,
    onSelectNode: (String, String) -> Unit,
    onTestGroup: (String) -> Unit,
    onRetry: () -> Unit,
    onOpenNode: (node: String, testUrl: String?) -> Unit,
    modifier: Modifier = Modifier,
    deepTesting: Boolean = false,
    deepCancelling: Boolean = false,
    deepResult: AdaptiveSpeedResult? = null,
    deepError: Boolean = false,
    onDeepCancel: (String) -> Unit = {},
    onDeepDismiss: () -> Unit = {},
    onDeepTest: (String, String, String, Boolean, Boolean) -> Unit = { _, _, _, _, _ -> },
) {
    var deepGroup by rememberSaveable { mutableStateOf<String?>(null) }
    var deepMember by rememberSaveable { mutableStateOf<String?>(null) }
    val groupToTest = deepGroup
    val memberToTest = deepMember
    if (groupToTest != null && memberToTest != null) {
        DeepProbeDialog(
            member = memberToTest,
            busy = deepTesting,
            cancelling = deepCancelling,
            result = deepResult,
            failed = deepError,
            onDismiss = { deepGroup = null; deepMember = null; onDeepDismiss() },
            onCancel = { onDeepCancel(groupToTest) },
            onConfirm = { url, upload, apply -> onDeepTest(groupToTest, memberToTest, url, upload, apply) },
        )
    }
    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .testTag("proxy_groups_root"),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val failed = state.status == ControllerStatus.Failed || state.status == ControllerStatus.Stale
        if (failed) {
            item {
                GlassCard {
                    Text(
                        text = stringResource(
                            if (state.status == ControllerStatus.Failed) R.string.proxy_groups_refresh_failed
                            else R.string.proxy_groups_refresh_stale,
                        ),
                        color = MaterialTheme.meowzAndroid.mutedText,
                    )
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.proxy_groups_retry)) }
                }
            }
        }
        if (state.waitingForProviders) {
            item {
                GlassCard {
                    Text(stringResource(R.string.controller_waiting_providers), color = MaterialTheme.meowzAndroid.mutedText)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.common_refresh)) }
                }
            }
        }
        if (state.groups.isEmpty() && !failed && !state.waitingForProviders) {
            item { Placeholder(state) }
        } else {
            items(state.groups, key = { it.name }) { group ->
                ProxyGroupCard(
                    group = group,
                    expanded = state.expandedGroup == group.name,
                    onToggleExpanded = { onToggleExpanded(group.name) },
                    onSelectNode = { node -> onSelectNode(group.name, node) },
                    onOpenNode = { node -> onOpenNode(node, group.testUrl) },
                    onTest = { onTestGroup(group.name) },
                    deepTesting = deepTesting || deepCancelling,
                    onDeepTest = { member -> deepGroup = group.name; deepMember = member },
                )
            }
        }
    }
}

/**
 * The tab's info button: a long press is not something anyone finds by
 * looking, so this says what a node row answers to and what its detail page
 * offers (the page's own row titles, so the two never drift).
 */
@Composable
fun ProxyGroupsTipsDialog(onDismiss: () -> Unit) {
    val details = listOf(R.string.proxy_detail_type, R.string.proxy_detail_udp) + ProxyProbe.entries.map { it.title }
    val body = MaterialTheme.typography.bodyMedium
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.proxy_groups_tips)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).testTag("proxy_groups_tips_dialog"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.proxy_groups_tips_tap), style = body)
                Spacer(Modifier.size(4.dp))
                Text(stringResource(R.string.proxy_groups_tips_long_press), style = body)
                details.forEach { label ->
                    Text("•  ${stringResource(label)}", style = body, modifier = Modifier.padding(start = 8.dp))
                }
                Spacer(Modifier.size(4.dp))
                Text(
                    text = stringResource(R.string.proxy_groups_tips_connect),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.meowzAndroid.mutedText,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        },
    )
}

/** Why there are no groups to show; the VPN switch itself lives on Home. */
@Composable
private fun Placeholder(state: ProxyGroupsUiState) {
    val message = when {
        state.state == BaseService.State.Connecting -> R.string.proxy_groups_connecting
        state.status == ControllerStatus.Loading -> R.string.controller_loading
        state.status == ControllerStatus.Ready -> R.string.proxy_no_groups
        !state.hasProfile -> R.string.proxy_no_subscription_hint
        else -> R.string.proxy_groups_disconnected
    }
    GlassCard {
        Text(
            text = stringResource(message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.meowzAndroid.mutedText,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        )
    }
}

@Composable
private fun ProxyGroupCard(
    group: ProxyGroupUi,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelectNode: (String) -> Unit,
    onOpenNode: (String) -> Unit,
    onTest: () -> Unit,
    deepTesting: Boolean,
    onDeepTest: (String) -> Unit,
) {
    val colors = MaterialTheme.meowzAndroid
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "chevron",
    )

    GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpanded)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = group.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = when {
                        group.adaptive != null || group.adaptiveConfigured -> stringResource(R.string.proxy_adaptive_type)
                        group.now.isBlank() || !group.selectable -> group.type
                        else -> "${group.type} · ${group.now}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedText,
                )
            }
            val testProgress = group.testProgress
            if (testProgress != null) {
                // Fills as members report in; eased so a burst of results
                // doesn't make it jump.
                val shown by animateFloatAsState(targetValue = testProgress, label = "testProgress")
                val testingLabel = stringResource(R.string.proxy_testing)
                // The button's footprint, so the chevron doesn't shift.
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        progress = { shown },
                        modifier = Modifier
                            .size(18.dp)
                            .semantics { contentDescription = testingLabel },
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                IconButton(onClick = onTest) {
                    Icon(
                        Icons.Filled.Bolt,
                        contentDescription = stringResource(R.string.proxy_url_test_all),
                        tint = colors.accent,
                    )
                }
            }
            Icon(
                imageVector = Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = colors.mutedText,
                modifier = Modifier.rotate(chevronRotation),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column {
                HorizontalDivider(color = colors.border)
                group.nodes.forEach { node ->
                    ProxyNodeRow(
                        node = node,
                        selectable = group.selectable,
                        onClick = { if (group.selectable) onSelectNode(node.name) else onOpenNode(node.name) },
                        onLongClick = { onOpenNode(node.name) },
                    )
                    group.adaptive?.members?.firstOrNull { it.name == node.name }?.let { member ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ShareBadge("TCP", member.tcpFraction)
                            ShareBadge("UDP", member.udpFraction)
                            TextButton(enabled = !deepTesting, onClick = { onDeepTest(node.name) }) {
                                Text(stringResource(R.string.proxy_adaptive_deep_test))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProxyNodeRow(node: ProxyNodeUi, selectable: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val colors = MaterialTheme.meowzAndroid
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClickLabel = stringResource(R.string.proxy_node_details),
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
            )
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectable) {
            Icon(
                imageVector = if (node.selected) {
                    Icons.Filled.CheckCircle
                } else {
                    Icons.Filled.RadioButtonUnchecked
                },
                contentDescription = null,
                tint = if (node.selected) colors.accent else colors.mutedText.copy(alpha = 0.5f),
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.size(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = node.name, style = MaterialTheme.typography.bodyMedium)
            val dialer = node.dialer?.let { stringResource(R.string.proxy_node_dialer, it) }
            if (node.type.isNotEmpty() || dialer != null) {
                Text(
                    text = buildAnnotatedString {
                        if (node.type.isNotEmpty()) {
                            withStyle(SpanStyle(color = colors.mutedText)) { append(node.type) }
                        }
                        if (dialer != null) {
                            if (node.type.isNotEmpty()) {
                                withStyle(SpanStyle(color = colors.mutedText)) { append(" · ") }
                            }
                            withStyle(SpanStyle(color = colors.accent)) { append(dialer) }
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DelayBadge(
            delayMs = (node.delay as? NodeDelay.Measured)?.ms,
            loading = node.delay == NodeDelay.Testing,
            timedOut = node.delay == NodeDelay.TimedOut,
        )
    }
}


@Composable
private fun ShareBadge(protocol: String, fraction: Float?) {
    val colors = MaterialTheme.meowzAndroid
    val label = if (fraction == null) "$protocol —" else "$protocol ${(fraction * 100).roundToInt()}%"
    Text(
        label,
        modifier = Modifier.background(
            colors.accent.copy(
                alpha = when {
                    fraction == null -> 0.04f
                    fraction <= 0f -> 0f
                    MaterialTheme.colorScheme.surface.luminance() < 0.5f -> 0.38f * sqrt(fraction)
                    else -> 0.22f * sqrt(fraction)
                },
            ),
            RoundedCornerShape(8.dp),
        ).padding(horizontal = 6.dp, vertical = 3.dp),
        color = MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
internal fun DeepProbeDialog(
    member: String,
    busy: Boolean,
    cancelling: Boolean,
    result: AdaptiveSpeedResult?,
    failed: Boolean,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: (String, Boolean, Boolean) -> Unit,
) {
    var endpoint by rememberSaveable(member) { mutableStateOf("") }
    var apply by rememberSaveable(member) { mutableStateOf(true) }
    var upload by rememberSaveable(member) { mutableStateOf(false) }
    val url = endpoint.trim().toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
    val locked = busy || cancelling
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    AlertDialog(
        onDismissRequest = { if (!locked) onDismiss() },
        title = { Text(stringResource(R.string.proxy_adaptive_deep_test) + " · " + member) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = endpoint,
                    modifier = Modifier.testTag("adaptive_probe_url"),
                    onValueChange = { endpoint = it },
                    enabled = !locked,
                    label = { Text(stringResource(R.string.proxy_adaptive_test_url)) },
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProbeDirection(
                        modifier = Modifier.weight(1f).testTag("adaptive_probe_download"),
                        label = stringResource(R.string.traffic_download),
                        selected = !upload,
                        enabled = !locked,
                        onSelect = { upload = false },
                    )
                    ProbeDirection(
                        modifier = Modifier.weight(1f).testTag("adaptive_probe_upload"),
                        label = stringResource(R.string.traffic_upload),
                        selected = upload,
                        enabled = !locked,
                        onSelect = { upload = true },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(modifier = Modifier.testTag("adaptive_probe_apply"), checked = apply, enabled = !locked, onCheckedChange = { apply = it })
                    Text(stringResource(R.string.proxy_adaptive_apply))
                }
                if (failed) Text(stringResource(R.string.proxy_detail_failed), modifier = Modifier.testTag("adaptive_probe_error"), color = MaterialTheme.colorScheme.error)
                if (result != null) {
                    Text(
                        modifier = Modifier.testTag("adaptive_probe_result"),
                        text = stringResource(
                            R.string.proxy_adaptive_result,
                            result.mbps,
                            stringResource(if (result.applied) R.string.proxy_adaptive_applied else R.string.proxy_adaptive_not_applied),
                        ) + " · " + (result.bytes / 1024.0).roundToInt() + " KiB",
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("adaptive_probe_start"),
                enabled = !locked && url != null,
                onClick = {
                    if (!locked && url != null) {
                        focus.clearFocus()
                        keyboard?.hide()
                        onConfirm(url.toString(), upload, apply)
                    }
                },
            ) {
                if (locked) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.proxy_adaptive_start))
            }
        },
        dismissButton = {
            if (locked) TextButton(modifier = Modifier.testTag("adaptive_probe_cancel"), enabled = !cancelling, onClick = onCancel) { Text(stringResource(android.R.string.cancel)) }
            else TextButton(modifier = Modifier.testTag("adaptive_probe_close"), onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}


@Composable
private fun ProbeDirection(
    modifier: Modifier,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = modifier
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .sizeIn(minHeight = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, enabled = enabled, onClick = null)
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.meowzAndroid.mutedText,
        )
    }
}
