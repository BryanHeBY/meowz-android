package io.github.bryanheby.meowz.android.vpn

import io.github.bryanheby.meowz.android.aidl.ControllerEndpoint
import io.github.bryanheby.meowz.android.aidl.VpnTunAddresses

data class VpnLifecycle(
    val state: ServiceState = ServiceState.Idle,
    val binding: Long = 0,
    val runId: String? = null,
    val profileId: Long? = null,
    val profileName: String = "",
    val controller: ControllerEndpoint? = null,
    val tunAddresses: VpnTunAddresses? = null,
    val mixedListener: io.github.bryanheby.meowz.android.contract.MixedListenerStatus? = null,
    val unixSocketPath: String? = null,
) {
    val session: ControllerSession?
        get() = if (
            state != ServiceState.Connected ||
            runId == null ||
            (controller == null && unixSocketPath == null)
        ) {
            null
        } else {
            ControllerSession(binding, runId, profileId, controller, unixSocketPath)
        }
}

/** Binder reconnect or daemon socket change invalidates in-flight work even if the engine survived. */
data class ControllerSession(
    val binding: Long,
    val runId: String,
    val profileId: Long?,
    val controller: ControllerEndpoint? = null,
    val unixSocketPath: String? = null,
)
