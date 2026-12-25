package io.github.bryanheby.meowz.android

import io.github.bryanheby.meowz.android.aidl.ControllerEndpoint
import io.github.bryanheby.meowz.android.vpn.ServiceState as State
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle

internal fun runningVpn(runId: String, binding: Long = 0, profileId: Long? = null) = VpnLifecycle(
    state = State.Connected,
    binding = binding,
    runId = runId,
    profileId = profileId,
    controller = ControllerEndpoint(22901, "a".repeat(64)),
)
