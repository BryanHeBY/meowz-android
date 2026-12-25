package io.github.bryanheby.meowz.android.ui.screens.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.aidl.VpnTunAddresses
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.preference.TunAddressStore
import io.github.bryanheby.meowz.android.preference.activePhysicalTunCidrs
import io.github.bryanheby.meowz.android.ui.components.NavRow
import io.github.bryanheby.meowz.android.ui.util.copyToClipboard
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TunAddressSettings(applied: VpnTunAddresses?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = stringResource(R.string.settings_tun_subnet)
    val preference by produceState<TunAddressPlan?>(null) {
        value = withContext(Dispatchers.IO) { TunAddressStore.default.load() }
    }
    val supported by produceState<Boolean?>(null) {
        value = withContext(Dispatchers.IO) { MeowzAndroidCore.tunAddressPlanSupported }
    }

    var editing by rememberSaveable { mutableStateOf(false) }
    var edited4 by rememberSaveable { mutableStateOf("") }
    var edited6 by rememberSaveable { mutableStateOf("") }
    var saved4 by rememberSaveable { mutableStateOf<String?>(null) }
    var saved6 by rememberSaveable { mutableStateOf<String?>(null) }
    var errorCode by rememberSaveable { mutableStateOf<Int?>(null) }
    var conflictCidr by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val saved = when {
        saved4 != null && saved6 != null -> TunAddressPlan.parse(saved4.orEmpty(), saved6.orEmpty())
        else -> preference
    }
    LaunchedEffect(preference) {
        if (editing && edited4.isEmpty() && edited6.isEmpty()) {
            preference?.let { plan ->
                edited4 = plan.ipv4Subnet
                edited6 = plan.ipv6Subnet
            }
        }
    }

    NavRow(
        icon = Icons.Filled.Public,
        title = title,
        subtitle = when {
            applied != null && saved != null &&
                (applied.ipv4Cidr != saved.ipv4Cidr ||
                    applied.ipv6Cidr?.let { it != saved.ipv6Cidr } == true) ->
                stringResource(R.string.settings_tun_active_and_saved, applied.ipv4Cidr, saved.ipv4Subnet)
            applied != null -> stringResource(R.string.settings_tun_active_summary, applied.ipv4Cidr)
            supported == false -> stringResource(R.string.settings_tun_unsupported)
            saved != null -> stringResource(R.string.settings_tun_next_summary, saved.ipv4Subnet)
            else -> stringResource(R.string.settings_tun_loading)
        },
        onClick = {
            edited4 = saved?.ipv4Subnet.orEmpty()
            edited6 = saved?.ipv6Subnet.orEmpty()
            errorCode = null
            conflictCidr = null
            editing = true
        },
        modifier = Modifier.testTag("settings_tun_subnet"),
    )

    if (!editing) return

    val editable = supported == true && saved != null
    val error = if (conflictCidr != null) {
        stringResource(R.string.settings_tun_overlap, conflictCidr.orEmpty())
    } else errorCode?.let { stringResource(it) }

    AlertDialog(
        onDismissRequest = { if (!saving) editing = false },
        title = { Text(title) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (applied == null) {
                    Text(stringResource(R.string.settings_tun_disconnected))
                } else {
                    CurrentTunAddress(
                        stringResource(R.string.settings_tun_active_ipv4),
                        applied.ipv4Cidr,
                        "settings_tun_copy_ipv4",
                    )
                    applied.ipv6Cidr?.let {
                        CurrentTunAddress(stringResource(R.string.settings_tun_active_ipv6), it, "settings_tun_copy_ipv6")
                    }
                }
                saved?.let { Text(stringResource(R.string.settings_tun_saved_ranges, it.ipv4Subnet, it.ipv6Subnet)) }
                Text(stringResource(when (supported) {
                    true -> R.string.settings_tun_details
                    false -> R.string.settings_tun_unsupported
                    null -> R.string.settings_tun_loading
                }))
                if (editable) {
                    OutlinedTextField(
                        value = edited4,
                        onValueChange = { edited4 = it.take(72); errorCode = null; conflictCidr = null },
                        label = { Text(stringResource(R.string.settings_tun_ipv4)) },
                        singleLine = true,
                        enabled = !saving,
                        isError = errorCode == R.string.settings_tun_ipv4_invalid,
                        modifier = Modifier.testTag("settings_tun_ipv4"),
                    )
                    OutlinedTextField(
                        value = edited6,
                        onValueChange = { edited6 = it.take(72); errorCode = null; conflictCidr = null },
                        label = { Text(stringResource(R.string.settings_tun_ipv6)) },
                        singleLine = true,
                        enabled = !saving,
                        isError = errorCode == R.string.settings_tun_ipv6_invalid,
                        modifier = Modifier.testTag("settings_tun_ipv6"),
                    )
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    TextButton(
                        enabled = !saving,
                        onClick = {
                            edited4 = TunAddressPlan.DEFAULT_IPV4_SUBNET
                            edited6 = TunAddressPlan.DEFAULT_IPV6_SUBNET
                            errorCode = null
                            conflictCidr = null
                        },
                    ) { Text(stringResource(R.string.settings_tun_reset)) }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = editable && !saving,
                onClick = {
                    val plan = TunAddressPlan.parse(edited4, edited6)
                    if (plan == null) {
                        errorCode = if (!TunAddressPlan.validIpv4Subnet(edited4)) {
                            R.string.settings_tun_ipv4_invalid
                        } else {
                            R.string.settings_tun_ipv6_invalid
                        }
                        return@TextButton
                    }
                    saving = true
                    scope.launch {
                        try {
                            conflictCidr = persistTunAddresses(context, plan)
                            if (conflictCidr == null) {
                                saved4 = plan.ipv4Subnet
                                saved6 = plan.ipv6Subnet
                                editing = false
                            }
                        } catch (_: IOException) {
                            errorCode = R.string.settings_tun_write_failed
                        } finally {
                            saving = false
                        }
                    }
                },
                modifier = Modifier.testTag("settings_tun_save"),
            ) { Text(stringResource(R.string.settings_tun_save_for_reconnect)) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { editing = false }) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

private suspend fun persistTunAddresses(context: Context, plan: TunAddressPlan): String? =
    withContext(Dispatchers.IO) {
        // Restoring compatibility defaults is always possible.
        val conflict = if (plan == TunAddressPlan.DEFAULT) null else plan.firstConflict(context.activePhysicalTunCidrs())
        if (conflict == null) TunAddressStore.default.save(plan)
        conflict
    }

@Composable
private fun CurrentTunAddress(label: String, cidr: String, testTag: String) {
    val context = LocalContext.current
    val copy = stringResource(R.string.settings_tun_copy, label)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.settings_tun_active_row, label, cidr), Modifier.weight(1f))
        IconButton(
            onClick = { context.copyToClipboard(label, cidr.substringBefore('/')) },
            modifier = Modifier.testTag(testTag),
        ) { Icon(Icons.Filled.ContentCopy, contentDescription = copy) }
    }
}
