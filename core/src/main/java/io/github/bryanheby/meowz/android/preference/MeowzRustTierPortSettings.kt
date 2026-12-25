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
fun HostedPortPreferenceStore.forgetNetwork(network: Long): Boolean {
    val before = load()
    if (before.issue != null) return false
    if (before.desired?.network != network) return true
    return when (val result = disable(before)) {
        is HostedPortPreferenceStore.WriteResult.Saved -> true
        is HostedPortPreferenceStore.WriteResult.Changed -> result.current.issue == null && result.current.desired?.network != network
        else -> false
    }
}
