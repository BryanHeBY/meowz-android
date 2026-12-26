package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.Core
import org.rusttier.android.HostedBootAutoConnectStore
import org.rusttier.android.HostedPortPreferenceStore
import org.rusttier.android.RustTierPortDraftStore

object MeowzRustTierPortSettings {
    val drafts by lazy { RustTierPortDraftStore.inStorage(Core.deviceStorage.noBackupFilesDir) }

    /** Same SDK-owned preference in the UI and VPN processes, even without an RT attachment. */
    val preferences by lazy { HostedPortPreferenceStore.inStorage(Core.deviceStorage.noBackupFilesDir) }

    val bootAutoConnect by lazy { HostedBootAutoConnectStore.inStorage(Core.deviceStorage.noBackupFilesDir) }
}

/** Clear only the network being removed, without replaying an Off over a newer setting. */
fun HostedPortPreferenceStore.forgetNetwork(network: Long, before: HostedPortPreferenceStore.Snapshot = load()): Boolean {
    if (before.issue != null) return false
    if (before.desired?.network == network) {
        when (val result = disable(before)) {
            is HostedPortPreferenceStore.WriteResult.Saved -> Unit
            is HostedPortPreferenceStore.WriteResult.Changed ->
                if (result.current.issue != null || result.current.desired?.network == network) return false
            else -> return false
        }
    }
    return load().let { it.issue == null && it.desired?.network != network }
}

/** Compare once. A CAS conflict on the same ID can be a new installation. */
fun HostedBootAutoConnectStore.forgetNetwork(network: Long, before: HostedBootAutoConnectStore.Snapshot = load()): Boolean {
    val id = network.toULong().toString(16).padStart(16, '0')
    if (before.issue != null) return false
    if (before.target?.networkId == id) {
        when (val result = clearTarget(before)) {
            is HostedBootAutoConnectStore.WriteResult.Saved -> Unit
            is HostedBootAutoConnectStore.WriteResult.Changed ->
                if (result.current.issue != null || result.current.target?.networkId == id) return false
            else -> return false
        }
    }
    return load().let { it.issue == null && it.target?.networkId != id }
}
