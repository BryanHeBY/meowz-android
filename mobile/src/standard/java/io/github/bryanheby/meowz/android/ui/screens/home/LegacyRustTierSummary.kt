package io.github.bryanheby.meowz.android.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.ui.FlavorUiHooks
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import org.rusttier.android.ui.R as RustTierUiR
import org.rusttier.android.ui.RustTierCopyStyle
import org.rusttier.android.ui.statusLabel

/** Home summary card reading directly from the unified RustTierHost state. */
@Composable
internal fun LegacyRustTierSummary(onOpen: () -> Unit) {
    val host = FlavorUiHooks.rustTierHost(LocalContext.current)
    val connection = host.connection.collectAsStateWithLifecycle().value
    val current = connection.profiles.values.firstOrNull { it.interfaceReady }
        ?: connection.profiles.values.firstOrNull()
        ?: connection
    val status = if (connection.selectedProfiles.isEmpty() && current.status == "DISCONNECTED") {
        stringResource(RustTierUiR.string.rusttier_disconnected)
    } else {
        val label = stringResource(statusLabel(current, RustTierCopyStyle.Hosted))
        val address = current.addresses.firstOrNull()?.substringBefore('/')
        if (current.interfaceReady && current.online && address != null) "$label · $address" else label
    }
    GlassCard {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(stringResource(R.string.tab_rusttier), style = MaterialTheme.typography.titleMedium)
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onOpen, modifier = Modifier.testTag("home_rusttier_details")) {
                Text(stringResource(RustTierUiR.string.rusttier_moon_endpoint_details))
            }
        }
    }
}
