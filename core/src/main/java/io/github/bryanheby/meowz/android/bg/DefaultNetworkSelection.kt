package io.github.bryanheby.meowz.android.bg

/**
 * Reduces the ordered framework callbacks for one registration. An announced
 * network is only a candidate until its capabilities identify a usable underlay.
 * Links can arrive before capabilities, and loss can precede either payload.
 */
internal class DefaultNetworkSelection<N : Any, C : Any, L : Any>(
    private val isUsable: (C) -> Boolean,
    private val onSelected: (N) -> Unit,
    private val onNetwork: (N?, C?) -> Unit,
    private val onLinks: (N, L) -> Unit,
) {
    private var selected: N? = null
    private var usable = false
    private var links: L? = null

    fun available(network: N) {
        if (network == selected) return
        selected = network
        // Even if we return to the previous handle before the intermediate
        // candidate is ready, it needs a fresh capabilities notification.
        usable = false
        links = null
        onSelected(network)
    }

    fun capabilities(network: N, capabilities: C?) {
        if (network != selected) return
        val wasUsable = usable
        usable = capabilities != null && isUsable(capabilities)
        if (!usable) {
            onNetwork(null, null)
            return
        }
        // A same-handle notification can change eligibility or let a consumer
        // retry a previously refused generation publication.
        onNetwork(network, capabilities)
        if (!wasUsable) links?.let { onLinks(network, it) }
    }

    fun linkProperties(network: N, properties: L) {
        if (network != selected) return
        links = properties
        if (usable) onLinks(network, properties)
    }

    fun lost(network: N) {
        if (network != selected) return
        selected = null
        usable = false
        links = null
        // Owners can still be using the last usable network while waiting
        // for this candidate. They need a loss notification even here.
        onNetwork(null, null)
    }
}
