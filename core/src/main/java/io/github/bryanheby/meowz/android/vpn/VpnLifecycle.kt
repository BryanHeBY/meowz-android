package io.github.bryanheby.meowz.android.vpn

import io.github.bryanheby.meowz.android.aidl.ControllerEndpoint
import io.github.bryanheby.meowz.android.aidl.VpnTunAddresses
import io.github.bryanheby.meowz.android.bg.BaseService

data class VpnLifecycle(
    val state: BaseService.State = BaseService.State.Idle,
    val binding: Long = 0,
    val runId: String? = null,
    val profileId: Long? = null,
    val profileName: String = "",
    val controller: ControllerEndpoint? = null,
    val tunAddresses: VpnTunAddresses? = null,
) {
    val session: ControllerSession?
        get() = if (state != BaseService.State.Connected || runId == null || controller == null) {
            null
        } else {
            ControllerSession(binding, runId, profileId, controller)
        }
}

/** Binder reconnect invalidates in-flight work even if the engine itself survived. */
data class ControllerSession(
    val binding: Long,
    val runId: String,
    val profileId: Long?,
    val controller: ControllerEndpoint,
)
