package io.github.bryanheby.meowz.android.bg

import org.rusttier.android.HostedRouteKey

/** Read-only proof for the existing packet actor, obtained after the native TUN ACK. */
internal class HostedServicePortAttachment private constructor(
    private val installation: Any,
    private val route: HostedRouteKey,
    private val installedNativeOwner: Long,
) {
    fun confirm(
        installationIsCurrent: () -> Boolean,
        descriptorIsValid: () -> Boolean,
        observeInstalledRoute: () -> HostedRouteKey?,
        nativeOwnerId: () -> Long,
    ): Boolean {
        if (!installationIsCurrent() || !descriptorIsValid()) return false
        if (nativeOwnerId() != installedNativeOwner || observeInstalledRoute() != route) return false
        // The native read can overlap retirement. Recheck both the installation and FD.
        return nativeOwnerId() == installedNativeOwner && installationIsCurrent() && descriptorIsValid()
    }

    fun belongsTo(currentInstallation: Any?): Boolean = currentInstallation === installation

    companion object {
        fun afterTransportAck(
            accepted: Boolean,
            installation: Any,
            route: HostedRouteKey,
            nativeOwnerBeforeAck: Long,
            nativeOwnerAfterAck: Long,
        ): HostedServicePortAttachment? =
            if (accepted && nativeOwnerBeforeAck > 0 && nativeOwnerBeforeAck == nativeOwnerAfterAck)
                HostedServicePortAttachment(installation, route, nativeOwnerAfterAck)
            else null
    }
}
