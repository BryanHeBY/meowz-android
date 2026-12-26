package io.github.bryanheby.meowz.android.ui.screens.perapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.bg.HostedAppCaptureIssue
import io.github.bryanheby.meowz.android.repo.InstalledApp
import io.github.bryanheby.meowz.android.repo.PerAppMode
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid

@Composable
fun PerAppProxyScreen(
    state: PerAppUiState,
    contentPadding: PaddingValues,
    onQueryChange: (String) -> Unit,
    onModeChange: (PerAppMode) -> Unit,
    onToggleApp: (String) -> Unit,
    iconLoader: suspend (String) -> android.graphics.drawable.Drawable?,
    modifier: Modifier = Modifier,
    onRetry: () -> Unit = {},
    onRebuild: () -> Unit = {},
) {
    if (state.loadFailed) {
        Column(Modifier.padding(contentPadding).padding(16.dp)) {
            Text(stringResource(R.string.perapp_read_failed))
            TextButton(onClick = onRetry) { Text(stringResource(R.string.common_retry)) }
            TextButton(onClick = onRebuild) { Text(stringResource(R.string.perapp_rebuild)) }
        }
        return
    }
    AppPicker(state, contentPadding, onQueryChange, onToggleApp, iconLoader, modifier) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            PerAppMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = state.mode == mode,
                    onClick = { onModeChange(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, PerAppMode.entries.size),
                ) {
                    Text(
                        stringResource(
                            when (mode) {
                                PerAppMode.Proxy -> R.string.perapp_mode_proxy
                                PerAppMode.Bypass -> R.string.perapp_mode_bypass
                            },
                        ),
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        val policyApplied = stringResource(R.string.perapp_currently_applied)
        val issueCount = state.selectedAppIssues.size
        if (issueCount > 0) {
            Text(
                text = stringResource(
                    R.string.perapp_status,
                    pluralStringResource(R.plurals.perapp_selected, state.selected.size, state.selected.size),
                    pluralStringResource(R.plurals.perapp_rule_attention, issueCount, "MeowZ", issueCount),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else Text(
            text = if (state.selected.isEmpty()) {
                stringResource(R.string.perapp_disabled_hint)
            } else {
                stringResource(
                    R.string.perapp_status,
                    pluralStringResource(
                        R.plurals.perapp_selected,
                        state.selected.size,
                        state.selected.size,
                    ),
                    if (state.currentPolicyApplied) policyApplied else stringResource(R.string.perapp_restart_required),
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.meowzAndroid.mutedText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun AppPicker(
    state: PerAppUiState,
    contentPadding: PaddingValues,
    onQueryChange: (String) -> Unit,
    onToggleApp: (String) -> Unit,
    iconLoader: suspend (String) -> android.graphics.drawable.Drawable?,
    modifier: Modifier = Modifier,
    editing: Boolean = true,
    showList: Boolean = true,
    scrollHeader: Boolean = false,
    header: @Composable () -> Unit,
) {
    if (state.loading) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    val controls: @Composable () -> Unit = {
        Column(modifier = Modifier.padding(horizontal = if (scrollHeader) 0.dp else 16.dp)) {
            header()
        }
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(top = contentPadding.calculateTopPadding()),
    ) {
        if (!scrollHeader) controls()
        val search: @Composable () -> Unit = {
            Column(modifier = Modifier.padding(horizontal = if (scrollHeader) 0.dp else 16.dp)) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = state.query,
                    onValueChange = onQueryChange,
                    placeholder = { Text(stringResource(R.string.perapp_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = editing,
                )
            }
        }

        if (showList && !scrollHeader) search()
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            if (scrollHeader) {
                item("picker_header") {
                    Column {
                        controls()
                        if (showList) search()
                    }
                }
            }
            if (showList) items(state.visibleApps, key = { it.packageName }) { app ->
                AppRow(
                    app = app,
                    checked = app.packageName in state.selected,
                    onToggle = { onToggleApp(app.packageName) },
                    iconLoader = iconLoader,
                    enabled = editing,
                    issue = state.selectedAppIssues[app.packageName],
                )
            }
        }
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    checked: Boolean,
    onToggle: () -> Unit,
    iconLoader: suspend (String) -> android.graphics.drawable.Drawable?,
    enabled: Boolean,
    issue: HostedAppCaptureIssue?,
) {
    // Loaded per row: resolving every installed app's icon up front costs
    // hundreds of PackageManager round trips.
    val icon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, app.packageName) {
        value = iconLoader(app.packageName)?.let { drawable ->
            runCatching { drawable.toBitmap(ICON_PX, ICON_PX).asImageBitmap() }.getOrNull()
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val bitmap = icon
        if (bitmap != null) {
            Image(bitmap = bitmap, contentDescription = null, modifier = Modifier.size(36.dp))
        } else {
            Icon(
                Icons.Filled.Android,
                contentDescription = null,
                tint = MaterialTheme.meowzAndroid.mutedText.copy(alpha = 0.5f),
                modifier = Modifier.size(36.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (app.label != app.packageName) Text(
                text = app.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.meowzAndroid.mutedText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (issue != null) AppRuleWarning(app.label, issue)
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = enabled)
    }
}

@Composable
private fun AppRuleWarning(label: String, issue: HostedAppCaptureIssue) {
    var open by remember(issue) { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(
            Icons.Filled.Warning,
            contentDescription = stringResource(R.string.perapp_rule_view_issue, label),
            tint = MaterialTheme.colorScheme.error,
        )
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(label) },
        text = {
            Text(stringResource(when (issue) {
                HostedAppCaptureIssue.ConfirmedUninstalled -> R.string.perapp_rule_uninstalled
                HostedAppCaptureIssue.MissingOrInvisible -> R.string.perapp_rule_missing_or_hidden
                HostedAppCaptureIssue.SharedPolicyConflict -> R.string.perapp_rule_shared_conflict
                HostedAppCaptureIssue.UnverifiedUid, HostedAppCaptureIssue.SelfSelection -> R.string.perapp_rule_unverified
            }))
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.ok)) }
        },
    )
}

private const val ICON_PX = 96
