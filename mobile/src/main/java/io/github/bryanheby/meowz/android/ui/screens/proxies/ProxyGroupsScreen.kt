package io.github.bryanheby.meowz.android.ui.screens.proxies

import androidx.compose.material3.Checkbox
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.luminance
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedFailure
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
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
    onOpenNode: (node: String, testUrl: String?, adaptiveGroup: String?) -> Unit,
    modifier: Modifier = Modifier,
    deepTesting: Boolean = false,
    deepCancelling: Boolean = false,
    deepResults: Map<AdaptiveProbeStep, AdaptiveProbeState> = emptyMap(),
    deepError: Boolean = false,
    onDeepCancel: (String) -> Unit = {},
    onDeepDismiss: () -> Unit = {},
    onDeepTest: (String, String?, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _, _ -> },
    onDeepTestMembers: ((String, List<String>, Boolean, Boolean, Boolean) -> Unit)? = null,
) {
    var deepGroup by rememberSaveable { mutableStateOf<String?>(null) }
    val groupToTest = deepGroup
    if (groupToTest != null) {
        val groupMembers = state.groups.firstOrNull { it.name == groupToTest }?.nodes.orEmpty().map { it.name }
        DeepProbeDialog(
            target = groupToTest,
            busy = deepTesting,
            cancelling = deepCancelling,
            results = deepResults,
            failed = deepError,
            members = groupMembers,
            onDismiss = { deepGroup = null
                onDeepDismiss() },
            onCancel = { onDeepCancel(groupToTest) },
            onConfirm = { download, upload, apply, selectedMembers ->
                if (onDeepTestMembers != null && selectedMembers != null) {
                    onDeepTestMembers(groupToTest, selectedMembers, download, upload, apply)
                } else {
                    onDeepTest(groupToTest, null, download, upload, apply)
                }
            },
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
                    onOpenNode = { node -> onOpenNode(node, group.testUrl, group.name.takeIf { group.adaptiveConfigured || group.adaptive != null }) },
                    onTest = { onTestGroup(group.name) },
                    deepTesting = deepTesting || deepCancelling,
                    onDeepTest = {
                        onDeepDismiss()
                        deepGroup = group.name
                        if (state.expandedGroup != group.name) onToggleExpanded(group.name)
                    },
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
    onDeepTest: () -> Unit,
) {
    val colors = MaterialTheme.meowzAndroid
    val adaptive = group.adaptive != null || group.adaptiveConfigured
    var sort by rememberSaveable(group.name) { mutableStateOf(AdaptiveShareSort.Source) }
    val shares = remember(group.nodes, group.adaptive) {
        val members = group.adaptive?.members.orEmpty().associateBy { it.name }
        group.nodes.associate { it.name to adaptiveShares(members[it.name], it.udpSupported) }
    }
    val tints = remember(group.adaptive) { adaptiveGroupTint(group.adaptive?.members.orEmpty()) }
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
            if (adaptive) {
                AdaptiveSortButton(sort = sort, onSelect = { sort = it })
            } else {
                GroupLatencyAction(group.testProgress, onTest)
            }
            Icon(
                imageVector = Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = colors.mutedText,
                modifier = Modifier.rotate(chevronRotation),
            )
        }

        if (adaptive) {
            Row(
                Modifier.fillMaxWidth().testTag("adaptive_group_actions"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val progress = group.testProgress
                OutlinedButton(
                    onClick = onTest,
                    enabled = group.nodes.isNotEmpty() && progress == null,
                    modifier = Modifier.weight(1f).testTag("adaptive_group_latency"),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    if (progress == null) Text(stringResource(R.string.proxy_adaptive_latency))
                    else Text(stringResource(R.string.proxy_testing))
                }
                OutlinedButton(
                    onClick = onDeepTest,
                    enabled = group.nodes.isNotEmpty() && !deepTesting,
                    modifier = Modifier.weight(1f).testTag("adaptive_group_probe"),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text(stringResource(R.string.proxy_adaptive_deep_test)) }
            }
        }
        if (group.testRetestFailed) {
            Text(
                stringResource(R.string.proxy_group_retest_failed),
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedText,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column {
                HorizontalDivider(color = colors.border)
                val nodes = if (adaptive) group.nodes.orderedByShare(sort, shares) else group.nodes
                nodes.forEach { node ->
                    if (adaptive) {
                        val tint = tints[node.name] ?: 0f
                        val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp)
                                .background(
                                    colors.accent.copy(alpha = tint * if (dark) 0.38f else 0.22f),
                                    RoundedCornerShape(8.dp),
                                )
                                .padding(horizontal = 8.dp),
                        ) {
                            ProxyNodeRow(
                                node = node, selectable = false,
                                onClick = { onOpenNode(node.name) }, onLongClick = { onOpenNode(node.name) },
                            )
                            val state = shares.getValue(node.name)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ShareBadge("TCP", state.tcp, tint, Modifier.weight(1f))
                                ShareBadge("UDP", state.udp, tint, Modifier.weight(1f))
                            }
                        }
                    } else {
                        ProxyNodeRow(
                            node = node,
                            selectable = group.selectable,
                            onClick = { if (group.selectable) onSelectNode(node.name) else onOpenNode(node.name) },
                            onLongClick = { onOpenNode(node.name) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProxyNodeRow(
    node: ProxyNodeUi,
    selectable: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = MaterialTheme.meowzAndroid
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("proxy_node_${node.name}")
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
            failed = node.delay == NodeDelay.Failed,
        )
    }
}


@Composable
private fun GroupLatencyAction(progress: Float?, onTest: () -> Unit) {
    if (progress == null) {
        IconButton(onClick = onTest) {
            Icon(
                Icons.Filled.Bolt,
                contentDescription = stringResource(R.string.proxy_url_test_all),
                tint = MaterialTheme.meowzAndroid.accent,
            )
        }
    } else {
        val shown by animateFloatAsState(targetValue = progress, label = "testProgress")
        val testing = stringResource(R.string.proxy_testing)
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                progress = { shown },
                modifier = Modifier.size(18.dp).semantics { contentDescription = testing },
                strokeWidth = 2.dp,
            )
        }
    }
}

@Composable
private fun AdaptiveSortButton(sort: AdaptiveShareSort, onSelect: (AdaptiveShareSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("adaptive_sort")) {
            Icon(
                Icons.AutoMirrored.Filled.Sort,
                contentDescription = stringResource(R.string.proxy_adaptive_sort),
                tint = if (sort == AdaptiveShareSort.Source) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.meowzAndroid.accent,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AdaptiveShareSort.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(when (option) {
                            AdaptiveShareSort.Source -> stringResource(R.string.proxy_adaptive_sort_source)
                            AdaptiveShareSort.Tcp -> stringResource(R.string.proxy_adaptive_sort_tcp)
                            AdaptiveShareSort.Udp -> stringResource(R.string.proxy_adaptive_sort_udp)
                        })
                    },
                    onClick = { onSelect(option); open = false },
                )
            }
        }
    }
}

@Composable
private fun ShareBadge(protocol: String, share: SchedulingShare, tint: Float, modifier: Modifier) {
    val colors = MaterialTheme.meowzAndroid
    val label = when (share) {
        SchedulingShare.Unknown -> "–"
        SchedulingShare.Unsupported -> stringResource(R.string.proxy_adaptive_unsupported)
        is SchedulingShare.Unavailable -> stringResource(R.string.proxy_adaptive_unavailable)
        is SchedulingShare.Reported -> {
            val tenths = (share.fraction * 1000).roundToInt()
            if (tenths % 10 == 0) "${tenths / 10}%" else "${tenths / 10}.${tenths % 10}%"
        }
    }
    val compact = when (share) {
        SchedulingShare.Unsupported -> "–"
        is SchedulingShare.Unavailable -> if (share.confirmedZero) "0%" else "–"
        else -> label
    }
    val accessibility = if (compact == label) Modifier else Modifier.clearAndSetSemantics {
        contentDescription = "$protocol $label"
    }
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    Text(
        "$protocol $compact",
        modifier = modifier.then(accessibility)
            .background(colors.accent.copy(alpha = 0.05f + tint * if (dark) 0.15f else 0.10f), RoundedCornerShape(8.dp))
            .padding(horizontal = 5.dp, vertical = 3.dp),
        color = MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.labelMedium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun AdaptiveMemberProbeAction(
    member: String,
    enabled: Boolean,
    testing: Boolean,
    cancelling: Boolean,
    results: Map<AdaptiveProbeStep, AdaptiveProbeState>,
    failed: Boolean,
    onDismissResult: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: (Boolean, Boolean, Boolean) -> Unit,
) {
    var open by rememberSaveable(member) { mutableStateOf(false) }
    OutlinedButton(
        modifier = Modifier.testTag("adaptive_member_deep_test"),
        enabled = enabled,
        onClick = {
            onDismissResult()
            open = true
        },
    ) { Text(stringResource(R.string.proxy_adaptive_deep_test)) }
    if (open) {
        DeepProbeDialog(
            target = member,
            busy = testing,
            cancelling = cancelling,
            results = results,
            failed = failed,
            onDismiss = {
                open = false
                onDismissResult()
            },
            onCancel = onCancel,
            onConfirm = { download, upload, apply, _ -> onConfirm(download, upload, apply) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeepProbeDialog(
    target: String,
    busy: Boolean,
    cancelling: Boolean,
    results: Map<AdaptiveProbeStep, AdaptiveProbeState>,
    failed: Boolean,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    members: List<String> = emptyList(),
    onConfirm: (download: Boolean, upload: Boolean, apply: Boolean, selectedMembers: List<String>?) -> Unit,
) {
    var apply by rememberSaveable(target) { mutableStateOf(true) }
    var download by rememberSaveable(target) { mutableStateOf(true) }
    var upload by rememberSaveable(target) { mutableStateOf(true) }
    var choosingSite by remember { mutableStateOf(false) }
    val excludedSaver = remember {
        listSaver<Set<String>, String>(save = { it.toList() }, restore = { it.toSet() })
    }
    var excludedMembers by rememberSaveable(target, stateSaver = excludedSaver) { mutableStateOf(emptySet()) }
    val selectedMembers = remember(members, excludedMembers) { members.filter { it !in excludedMembers } }
    val locked = busy || cancelling
    AlertDialog(
        onDismissRequest = { if (!locked) onDismiss() },
        title = { Text(stringResource(R.string.proxy_adaptive_deep_test) + " · " + target) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.proxy_adaptive_site), style = MaterialTheme.typography.labelMedium)
                Box {
                    OutlinedButton(
                        onClick = { choosingSite = true },
                        enabled = !locked,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.fillMaxWidth().testTag("adaptive_probe_site"),
                    ) {
                        Text(
                            "Cloudflare · speed.cloudflare.com",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    DropdownMenu(expanded = choosingSite, onDismissRequest = { choosingSite = false }) {
                        DropdownMenuItem(text = { Text("Cloudflare · speed.cloudflare.com") }, onClick = { choosingSite = false })
                    }
                }
                if (members.size > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        members.forEach { member ->
                            val selected = member !in excludedMembers
                            FilterChip(
                                selected = selected,
                                enabled = !locked,
                                onClick = {
                                    excludedMembers = if (selected) excludedMembers + member
                                    else excludedMembers - member
                                },
                                label = { Text(member, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = download, enabled = !locked, onCheckedChange = { download = it },
                        modifier = Modifier.testTag("adaptive_probe_download"),
                    )
                    Text(stringResource(R.string.traffic_download), modifier = Modifier.weight(1f))
                    Checkbox(
                        checked = upload, enabled = !locked, onCheckedChange = { upload = it },
                        modifier = Modifier.testTag("adaptive_probe_upload"),
                    )
                    Text(stringResource(R.string.traffic_upload), modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        modifier = Modifier.testTag("adaptive_probe_apply"),
                        checked = apply, enabled = !locked, onCheckedChange = { apply = it },
                    )
                    Text(stringResource(R.string.proxy_adaptive_apply))
                }
                if (failed) Text(
                    stringResource(R.string.proxy_detail_failed), modifier = Modifier.testTag("adaptive_probe_error"),
                    color = MaterialTheme.colorScheme.error,
                )
                results.entries.groupBy { it.key.member }.forEach { (member, steps) ->
                    Text(member, style = MaterialTheme.typography.titleSmall)
                    steps.forEach { (step, state) ->
                        val direction = stringResource(
                            if (step.direction == AdaptiveProbeDirection.Download) R.string.traffic_download
                            else R.string.traffic_upload,
                        )
                        val description = when (state) {
                            AdaptiveProbeState.Waiting -> stringResource(R.string.proxy_adaptive_waiting)
                            AdaptiveProbeState.Running -> stringResource(R.string.proxy_testing)
                            is AdaptiveProbeState.Failed -> stringResource(state.reason.label())
                            AdaptiveProbeState.Busy -> stringResource(R.string.proxy_adaptive_busy)
                            AdaptiveProbeState.Cancelled -> stringResource(R.string.proxy_adaptive_cancelled)
                            AdaptiveProbeState.Skipped -> stringResource(R.string.proxy_adaptive_skipped)
                            AdaptiveProbeState.OverBudget -> stringResource(R.string.proxy_adaptive_over_budget)
                            AdaptiveProbeState.Unconfirmed -> stringResource(R.string.proxy_adaptive_unconfirmed)
                            is AdaptiveProbeState.Incomplete -> stringResource(
                                if (state.bytes == 0L) R.string.proxy_adaptive_empty_body else R.string.proxy_adaptive_short_body,
                                state.bytes, state.httpStatus,
                            )
                            is AdaptiveProbeState.Complete -> stringResource(
                                R.string.proxy_adaptive_result,
                                state.result.mbps,
                                stringResource(if (state.result.applied) R.string.proxy_adaptive_applied else R.string.proxy_adaptive_not_applied),
                            ) + (state.httpStatus?.let {
                                " · " + stringResource(R.string.proxy_adaptive_confirmed_bytes, state.result.bytes, it)
                            } ?: (" · " + (state.result.bytes / 1024.0).roundToInt() + " KiB")) +
                                if (step.direction == AdaptiveProbeDirection.Download &&
                                    (state.result.timeLimited || state.result.bytes < MeowzAndroidApi.ADAPTIVE_SPEED_BYTES)
                                ) " · " + stringResource(R.string.proxy_adaptive_partial) else ""
                        }
                        val textColor = when (state) {
                            is AdaptiveProbeState.Failed, AdaptiveProbeState.Busy -> MaterialTheme.colorScheme.error
                            AdaptiveProbeState.Waiting, AdaptiveProbeState.Skipped, AdaptiveProbeState.Cancelled ->
                                MaterialTheme.meowzAndroid.mutedText
                            else -> Color.Unspecified
                        }
                        Text(
                            "$direction · $description",
                            modifier = Modifier.testTag("adaptive_probe_result"),
                            style = MaterialTheme.typography.bodySmall,
                            color = textColor,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("adaptive_probe_start"),
                enabled = !locked && (download || upload) && (members.size <= 1 || selectedMembers.isNotEmpty()),
                onClick = { onConfirm(download, upload, apply, if (members.size > 1) selectedMembers else null) },
            ) {
                if (locked) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.proxy_adaptive_start))
            }
        },
        dismissButton = {
            if (locked) {
                TextButton(modifier = Modifier.testTag("adaptive_probe_cancel"), enabled = !cancelling, onClick = onCancel) {
                    Text(stringResource(android.R.string.cancel))
                }
            } else {
                TextButton(modifier = Modifier.testTag("adaptive_probe_close"), onClick = onDismiss) {
                    Text(stringResource(R.string.common_close))
                }
            }
        },
    )
}

private fun AdaptiveSpeedFailure.label(): Int = when (this) {
    AdaptiveSpeedFailure.Conflict -> R.string.proxy_adaptive_conflict
    AdaptiveSpeedFailure.SetupTimeout -> R.string.proxy_adaptive_setup_timeout
    AdaptiveSpeedFailure.TransferTimeout -> R.string.proxy_adaptive_transfer_timeout
    AdaptiveSpeedFailure.ReceiptTimeout -> R.string.proxy_adaptive_receipt_timeout
    AdaptiveSpeedFailure.UploadTimeout -> R.string.proxy_adaptive_upload_timeout
    AdaptiveSpeedFailure.ControllerTimeout -> R.string.proxy_adaptive_controller_timeout
    AdaptiveSpeedFailure.SiteRejected -> R.string.proxy_adaptive_site_rejected
    AdaptiveSpeedFailure.Busy -> R.string.proxy_adaptive_busy
    AdaptiveSpeedFailure.Cancelled -> R.string.proxy_adaptive_cancelled
    AdaptiveSpeedFailure.Other -> R.string.proxy_detail_failed
}
