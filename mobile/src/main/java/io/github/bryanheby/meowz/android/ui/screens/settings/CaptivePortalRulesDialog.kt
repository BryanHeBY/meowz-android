package io.github.bryanheby.meowz.android.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.preference.AddCaptivePortalRuleResult
import io.github.bryanheby.meowz.android.preference.BUILTIN_CAPTIVE_PORTAL_DOMAINS
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidTextStyles
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import kotlinx.coroutines.launch

/**
 * Manages user-added captive-portal bypass rules alongside a collapsible view
 * of the built-in portal and OEM connectivity-check domains.
 */
@Composable
fun CaptivePortalRulesDialog(
    customRules: List<String>,
    onAddRule: suspend (String) -> AddCaptivePortalRuleResult,
    onRemoveRule: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.meowzAndroid
    var draft by remember { mutableStateOf("") }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var showBuiltins by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun submit() {
        if (saving || draft.isBlank()) return
        val rule = draft
        saving = true
        scope.launch {
            try {
                when (onAddRule(rule)) {
                    is AddCaptivePortalRuleResult.Added -> {
                        draft = ""
                        errorRes = null
                    }
                    AddCaptivePortalRuleResult.Duplicate -> errorRes = R.string.settings_captive_portal_rule_duplicate
                    AddCaptivePortalRuleResult.Invalid -> errorRes = R.string.settings_captive_portal_rule_invalid
                    AddCaptivePortalRuleResult.SaveFailed -> errorRes = R.string.settings_captive_portal_save_failed
                }
            } finally {
                saving = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_captive_portal_rules)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_captive_portal_rules_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedText,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedTextField(
                        value = draft,
                        enabled = !saving,
                        onValueChange = {
                            draft = it
                            if (errorRes != null) errorRes = null
                        },
                        placeholder = {
                            Text(
                                text = stringResource(R.string.settings_captive_portal_rule_placeholder),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        isError = errorRes != null,
                        supportingText = errorRes?.let { res ->
                            { Text(stringResource(res)) }
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = ::submit,
                        enabled = !saving && draft.isNotBlank(),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = stringResource(R.string.settings_captive_portal_rule_add),
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.settings_captive_portal_custom_header),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.mutedText,
                )
                if (customRules.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_captive_portal_custom_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedText,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        customRules.forEach { rule ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = rule,
                                    style = MaterialTheme.typography.bodySmall.merge(MeowzAndroidTextStyles.monoDigits),
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                IconButton(
                                    onClick = { onRemoveRule(rule) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = stringResource(
                                            R.string.settings_captive_portal_rule_remove,
                                        ),
                                        tint = colors.mutedText,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                HorizontalDivider(color = colors.border)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showBuiltins = !showBuiltins }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            R.string.settings_captive_portal_builtin_header,
                            BUILTIN_CAPTIVE_PORTAL_DOMAINS.size,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.mutedText,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (showBuiltins) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        tint = colors.mutedText,
                        modifier = Modifier.size(18.dp),
                    )
                }

                if (showBuiltins) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        BUILTIN_CAPTIVE_PORTAL_DOMAINS.forEach { domain ->
                            Text(
                                text = domain,
                                style = MaterialTheme.typography.bodySmall.merge(MeowzAndroidTextStyles.monoDigits),
                                color = colors.mutedText,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_captive_portal_done))
            }
        },
    )
}
