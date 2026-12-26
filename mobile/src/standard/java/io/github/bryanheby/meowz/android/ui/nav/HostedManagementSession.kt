package io.github.bryanheby.meowz.android.ui.nav

/**
 * Reconnecting to the same numeric owner creates a new object. Commands retain the exact
 * instance that accepted them, so a previous Binder result cannot finish a later refresh.
 */
internal class HostedManagementSession(
    val owner: RustTierTrialUiOwnerKey,
    val installation: Long?,
    private val network: String?,
    private val binding: Long = 0,
    private val runId: String? = null,
) {
    private var refreshing: String? = null

    fun matches(candidate: RustTierTrialUiOwnerKey, sequence: Long?, networkId: String?,
                serviceBinding: Long = 0, currentRun: String? = null): Boolean =
        owner == candidate && installation == sequence && network == networkId && isBoundTo(serviceBinding, currentRun)

    fun isBoundTo(serviceBinding: Long, currentRun: String?): Boolean =
        binding == serviceBinding && runId == currentRun

    fun abandonRefresh() {
        refreshing = null
    }

    fun beginRefresh(id: String): Boolean {
        if (refreshing != null) return false
        refreshing = id
        return true
    }

    fun awaiting(id: String): Boolean = refreshing == id

    // The SDK starts its own queued Moon probes immediately after asking for
    // peers. Never make an independent list read a second terminal for this ID.
    fun completePeerRefresh(id: String, result: RustTierTrialCommandResult): HostedPeerRefreshResult? {
        if (!finishRefresh(id)) return null
        return RustTierTrialUiCommandWire.peerRefreshResult(id, result)
    }

    fun finishRefresh(id: String): Boolean {
        if (!awaiting(id)) return false
        refreshing = null
        return true
    }
}
