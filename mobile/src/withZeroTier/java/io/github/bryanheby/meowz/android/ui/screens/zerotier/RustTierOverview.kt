package io.github.bryanheby.meowz.android.ui.screens.zerotier

import android.content.ClipData
import android.content.ClipboardManager
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.preference.ThemeMode
import io.github.bryanheby.meowz.android.repo.OverlayStatus
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import org.json.JSONArray
import org.json.JSONObject

internal val RustTierIcon: ImageVector by lazy {
    ImageVector.Builder("RustTier", 24.dp, 24.dp, 64f, 64f)
        .addPath(
            pathData = PathParser()
                .parsePathString("M13,13H51M32,13V25M41.7,34.7A9.7,9.7 0,1 1,22.3 34.7A9.7,9.7 0,1 1,41.7 34.7M24.5,40.8V54M36,43.6L45,54")
                .toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 4.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        .build()
}

internal enum class RustTierTab(val route: String, @get:StringRes val label: Int, val icon: ImageVector) {
    Networks("networks", R.string.zt_networks, RustTierIcon),
    Peers("peers", R.string.zt_peers, Icons.Filled.Groups),
    Diagnostics("diagnostics", R.string.zt_diagnostics, Icons.Filled.MonitorHeart),
    Settings("settings", R.string.settings_title, Icons.Filled.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RustTierTabs(selected: RustTierTab, onSelect: (RustTierTab) -> Unit) {
    PrimaryTabRow(
        selectedTabIndex = selected.ordinal,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.meowzAndroid.accent,
    ) {
        RustTierTab.entries.forEach { tab ->
            Tab(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                modifier = Modifier.testTag("rusttier_tab_${tab.route}"),
                icon = { Icon(tab.icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                text = {
                    Text(
                        stringResource(tab.label),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
            )
        }
    }
}

@Composable
internal fun RustTierStatusBadge(label: String, tone: Color = MaterialTheme.meowzAndroid.mutedText) {
    Text(
        label,
        color = tone,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier
            .background(tone.copy(alpha = 0.10f), CircleShape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    )
}

@Composable
internal fun RustTierDiagnostics(status: OverlayStatus?, label: String) {
    val context = LocalContext.current
    val title = stringResource(R.string.zt_diagnostics)
    GlassCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                RustTierStatusBadge(label)
            }
            status?.node?.let { DiagnosticValue(R.string.zt_node_id, it) }
            status?.network?.takeIf(String::isNotBlank)?.let { DiagnosticValue(R.string.zt_network_id, it) }
            status?.ip?.let { DiagnosticValue(R.string.zt_vpn_addresses, it) }
            status?.mtu?.let { DiagnosticValue(R.string.zt_mtu, it.toString()) }
            status?.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FilledTonalButton(
                onClick = {
                    val report = JSONObject()
                        .put("status", status?.phase ?: "stopped")
                        .put("nodeId", status?.node)
                        .put("networkId", status?.network)
                        .put("address", status?.ip)
                        .put("mtu", status?.mtu)
                        .put("effectiveRoutes", JSONArray(status?.effectiveRoutes.orEmpty()))
                        .put("peerCount", status?.peers?.size)
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(title, report.toString(2)))
                },
                modifier = Modifier.testTag("rusttier_copy_diagnostics"),
            ) { Text(stringResource(R.string.zt_copy_diagnostics)) }
        }
    }
}

@Composable
private fun DiagnosticValue(@StringRes label: Int, value: String) {
    Column {
        Text(stringResource(label), color = MaterialTheme.meowzAndroid.mutedText, style = MaterialTheme.typography.labelMedium)
        Text(value, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun RustTierSettings(canEditAppRules: Boolean, openMoons: () -> Unit, openAppRules: () -> Unit) {
    val appearance by AppGraph.themeMode.mode.collectAsStateWithLifecycle()
    GlassCard(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.titleMedium)
        ThemeMode.entries.forEach { mode ->
            val label = when (mode) {
                ThemeMode.SYSTEM -> R.string.theme_mode_system
                ThemeMode.LIGHT -> R.string.theme_mode_light
                ThemeMode.DARK -> R.string.theme_mode_dark
            }
            Row(
                Modifier.fillMaxWidth()
                    .selectable(appearance == mode, role = Role.RadioButton, onClick = { AppGraph.themeMode.set(mode) })
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = appearance == mode, onClick = null)
                Text(stringResource(label))
            }
        }
    }
    GlassCard(Modifier.fillMaxWidth()) {
        TextButton(onClick = openMoons) { Text(stringResource(R.string.zt_moon_orbits)) }
        TextButton(onClick = openAppRules, enabled = canEditAppRules) { Text(stringResource(R.string.zt_apps_title)) }
    }
}
