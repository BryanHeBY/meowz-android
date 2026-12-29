package io.github.bryanheby.meowz.android.ui.screens.home

import android.graphics.drawable.Drawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.VpnKeyOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bryanheby.meowz.android.BuildConfig
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.RouteMode
import io.github.bryanheby.meowz.android.ui.FlavorUiHooks
import io.github.bryanheby.meowz.android.ui.components.ControllerMessage
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficRow
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.NavRow
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficDetailsUiState
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import io.github.bryanheby.meowz.android.vpn.ServiceState

/**
 * The Home tab: the VPN switch with the mode it routes in, what it is doing,
 * then the way into the rules it routes by — the first tab of meow-ios — and
 * today's top traffic.
 * Subscriptions are a page of their own, opened from the app bar; proxy
 * groups have a tab.
 *
 * @param onOpenSubscriptions opens the Subscriptions page, also from the
 *   prompt shown while no profile is selected.
 * @param topTraffic today's traffic ledger, grouped as [TopTrafficCard] picks.
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    contentPadding: PaddingValues,
    vpnIssue: String?,
    onToggle: (Boolean) -> Unit,
    onToggleProxyForwarding: (Boolean) -> Unit,
    onSelectRouteMode: (RouteMode) -> Unit,
    onRetryRouteMode: () -> Unit,
    exitIp: ExitIpUiState,
    exitNat: NatUiState,
    onRefreshExitIp: () -> Unit,
    onOpenSubscriptions: () -> Unit,
    onProxyServers: () -> Unit,
    onZeroTier: () -> Unit,
    onRules: () -> Unit,
    topTraffic: TrafficDetailsUiState,
    appIcon: suspend (packageName: String) -> Drawable?,
    onTopTrafficGroup: (TrafficGroup) -> Unit,
    onOpenTraffic: (TrafficGroup) -> Unit,
    onOpenTrafficRow: (TrafficGroup, TrafficRow) -> Unit,
    modifier: Modifier = Modifier,
    onOpenRustTier: (() -> Unit)? = null,
    onOpenMixedListener: (() -> Unit)? = null,
) {
    val offlineHint = stringResource(R.string.settings_engine_offline)

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            // The e2e harness waits on this tag rather than on localized text.
            .testTag("home_root"),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatusCard(
                state = state,
                onToggle = onToggle,
                onToggleProxyForwarding = onToggleProxyForwarding,
                onSelectRouteMode = onSelectRouteMode,
                onRetryRouteMode = onRetryRouteMode,
            )
        }
        if (vpnIssue != null) {
            item {
                Text(
                    vpnIssue,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("home_vpn_issue"),
                )
            }
        }
        if (state.mixedListener != null || (state.isConnected && state.proxyForwarding)) {
            item {
                io.github.bryanheby.meowz.android.ui.screens.overrideconfig.MixedListenerCard(
                    state.mixedListener, onOpenMixedListener,
                )
            }
        }
        with(FlavorUiHooks) {
            addHomeFlavorBanner(onOpenZeroTier = onZeroTier, onOpenRustTier = onOpenRustTier)
        }

        // The switch stays disabled until a profile is selected, and the list
        // to pick one from is on the Subscriptions page, so point there.
        if (state.profileLoaded && !state.hasProfile) {
            item { NoProfileCard(onAdd = onOpenSubscriptions) }
        }

        if (exitIp != ExitIpUiState.Hidden && !(state.isConnected && !state.proxyForwarding)) {
            item { ExitIpCard(state = exitIp, nat = exitNat, onRefresh = onRefreshExitIp) }
        }

        // Provider nodes and rules read the engine's controller API, so they
        // are only reachable while the VPN is up.
        item {
            GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                NavRow(
                    title = stringResource(R.string.proxy_servers_title),
                    icon = Icons.Filled.Dns,
                    onClick = onProxyServers,
                    enabled = state.isConnected && state.hasProfile && state.proxyForwarding,
                    subtitle = offlineHint.takeUnless { state.isConnected && state.hasProfile && state.proxyForwarding },
                )
                androidx.compose.material3.HorizontalDivider(color = MaterialTheme.meowzAndroid.border)
                NavRow(
                    title = stringResource(R.string.rules_title),
                    icon = Icons.AutoMirrored.Filled.List,
                    onClick = onRules,
                    enabled = state.isConnected && state.hasProfile && state.proxyForwarding,
                    subtitle = offlineHint.takeUnless { state.isConnected && state.hasProfile && state.proxyForwarding },
                )
            }
        }

        // The ledger is read from its file, so the card stays while the VPN
        // is down; it waits for the first read rather than flash empty.
        if (topTraffic.report != null || topTraffic.error != null) {
            item {
                TopTrafficCard(
                    state = topTraffic,
                    appIcon = appIcon,
                    onGroupChange = onTopTrafficGroup,
                    onOpen = onOpenTraffic,
                    onOpenRow = onOpenTrafficRow,
                )
            }
        }
    }
}

/**
 * The switch and the mode it routes in, one card: how the tunnel runs is
 * part of turning it on, and the mode is picked before a connect as often
 * as during one.
 */
@Composable
private fun StatusCard(
    state: HomeUiState,
    onToggle: (Boolean) -> Unit,
    onToggleProxyForwarding: (Boolean) -> Unit,
    onSelectRouteMode: (RouteMode) -> Unit,
    onRetryRouteMode: () -> Unit,
) {
    val colors = MaterialTheme.meowzAndroid
    val proxyStateKnown = state.state != ServiceState.Idle
    val proxyAppearsOn = if (BuildConfig.RUSTTIER_PRIVATE_TRIAL)
        state.isConnected && state.proxyForwarding else state.isConnected || state.state == ServiceState.Stopping
    val recovering = state.isConnected && state.proxyRecovering
    val label = stringResource(
        when (state.state) {
            ServiceState.Connected -> when {
                recovering -> R.string.home_connecting
                proxyAppearsOn -> R.string.home_connected
                else -> R.string.home_disconnected
            }
            ServiceState.Connecting -> R.string.home_connecting
            ServiceState.Stopping -> R.string.home_disconnecting
            ServiceState.Stopped -> R.string.home_disconnected
            ServiceState.Idle -> R.string.home_status_unavailable
        },
    )
    val tint = when (state.state) {
        ServiceState.Connected -> when {
            recovering -> colors.warning
            proxyAppearsOn -> colors.connected
            else -> colors.mutedText
        }
        ServiceState.Connecting, ServiceState.Stopping -> colors.warning
        else -> colors.mutedText
    }

    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(tint.copy(alpha = 0.14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (proxyAppearsOn || recovering || !proxyStateKnown) {
                        Icons.Filled.VpnKey
                    } else {
                        Icons.Filled.VpnKeyOff
                    },
                    contentDescription = null,
                    tint = tint,
                )
            }
            Spacer(Modifier.size(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium,
                    color = tint,
                )
                Text(
                    text = state.profileName.ifEmpty { stringResource(R.string.subs_none) },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedText,
                )
            }
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                if (state.isBusy || recovering) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp).testTag("vpn_transition_progress"),
                        color = colors.mutedText,
                        strokeWidth = 2.dp,
                    )
                }
            }
            if (proxyStateKnown) {
                val toggleLabel = stringResource(R.string.home_vpn_toggle)
                Switch(
                    // A pending repair keeps the user's intent visible and cancellable.
                    checked = proxyAppearsOn || recovering,
                    onCheckedChange = onToggle,
                    enabled = !state.isBusy && (state.hasProfile || state.isConnected),
                    modifier = Modifier
                        .testTag("vpn_switch")
                        .semantics {
                            contentDescription = toggleLabel
                            if (state.isBusy || recovering) stateDescription = label
                        },
                )
            } else {
                // Idle means the service hasn't confirmed its status. An
                // unchecked switch would misleadingly report a closed VPN.
                Spacer(Modifier.size(width = 52.dp, height = 48.dp))
            }
        }
        FlavorUiHooks.HomeForwardingControls(state, onToggleProxyForwarding)
        HorizontalDivider(color = colors.border, modifier = Modifier.padding(vertical = 14.dp))
        RouteModePicker(
            mode = state.routeMode,
            // Usable while disconnected too: the pick applies on the next connect.
            enabled = !state.isBusy && state.hasProfile && state.proxyForwarding &&
                (!state.isConnected && state.routeModeStatus == ControllerStatus.Offline ||
                    state.routeModeStatus == ControllerStatus.Ready),
            onSelect = onSelectRouteMode,
        )
        if (state.isConnected && state.routeModeStatus != ControllerStatus.Ready) {
            ControllerMessage(state.routeModeStatus, onRetryRouteMode)
        }
    }
}

@Composable
private fun NoProfileCard(onAdd: () -> Unit) {
    GlassCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.CloudOff,
                contentDescription = null,
                tint = MaterialTheme.meowzAndroid.mutedText.copy(alpha = 0.6f),
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.subs_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.meowzAndroid.mutedText,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onAdd) { Text(stringResource(R.string.subs_add)) }
        }
    }
}

@Composable
private fun RouteModePicker(mode: RouteMode, enabled: Boolean, onSelect: (RouteMode) -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Route,
                contentDescription = null,
                tint = MaterialTheme.meowzAndroid.accent,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = stringResource(R.string.home_route_mode),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        Spacer(Modifier.height(10.dp))
        // Three segments leave ~75dp per label on a 360dp phone, so the fill
        // marks the selection rather than a checkmark (which would take 26dp),
        // and a label that still does not fit (Russian "Глобальный") shrinks
        // instead of wrapping into a taller segment. Each segment otherwise
        // takes its own label's height, and Burmese lines are taller than the
        // Latin "Global" between them, so all three fill the tallest.
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            RouteMode.entries.forEachIndexed { index, entry ->
                SegmentedButton(
                    selected = mode == entry,
                    onClick = { if (mode != entry) onSelect(entry) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index, RouteMode.entries.size),
                    modifier = Modifier.fillMaxHeight().testTag("route_mode_${entry.wire}"),
                    icon = {},
                ) {
                    Text(
                        stringResource(
                            when (entry) {
                                RouteMode.Rule -> R.string.route_mode_rule
                                RouteMode.Global -> R.string.route_mode_global
                                RouteMode.Direct -> R.string.route_mode_direct
                            },
                        ),
                        maxLines = 1,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = 10.sp,
                            maxFontSize = LocalTextStyle.current.fontSize,
                        ),
                    )
                }
            }
        }
    }
}
