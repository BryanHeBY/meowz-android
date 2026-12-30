package io.github.bryanheby.meowz.android.bg

/**
 * A hosted SDK offer needs both Android route admission and transport binding.
 * Preserve the exact generation/underlay checks around each independent phase.
 * On failure the owner is never published; the existing handoff transaction
 * restores the previous installation or retires the uninstalled preview.
 */
internal fun acknowledgeHostedInstallation(
    currentFailure: () -> String?,
    acknowledgeRoute: () -> Boolean,
    acknowledgeTransport: () -> Boolean,
): String? {
    currentFailure()?.let { return it }
    if (!runCatching(acknowledgeRoute).getOrDefault(false)) {
        return currentFailure() ?: "native_route_ack_rejected"
    }
    currentFailure()?.let { return it }
    if (!runCatching(acknowledgeTransport).getOrDefault(false)) {
        return currentFailure() ?: "native_installation_rejected"
    }
    return currentFailure()
}
