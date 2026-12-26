package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState

/** Binder loss and a queued stop carry no evidence that the previous reader retired. */
internal fun HostedVpnModeState?.confirmsRustTierExit(previousGeneration: Long): Boolean =
    this != null && generation > previousGeneration &&
        !actualRustTier && !desiredRustTier && recoveringRustTierNetwork == null &&
        (phase == "Applied" || phase == "Idle") && systemFailure == null && rustTierFailure == null
