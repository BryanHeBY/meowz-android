package io.github.bryanheby.meowz.android.analytics

import android.content.Context

/** No-op analytics in the KSU build (no Firebase dependency). */
@Suppress("UNUSED_PARAMETER")
class Analytics(context: Context) {
    fun vpnConnect() = Unit
    fun vpnDisconnect() = Unit
    fun vpnStateChange(state: String, profile: String) = Unit
    fun subscriptionAdd() = Unit
    fun subscriptionEdit() = Unit
    fun subscriptionDelete() = Unit
    fun subscriptionRefresh() = Unit
    fun profileSelect() = Unit
    fun proxyNodeSelect(proxyName: String) = Unit
    fun routeModeSelect(mode: String) = Unit
    fun profileYamlEdit() = Unit
    fun profileYamlRevert() = Unit
    fun profileDuplicate() = Unit
    fun perAppProxySave(mode: String) = Unit
    fun configImport() = Unit
    fun configExport() = Unit
}
