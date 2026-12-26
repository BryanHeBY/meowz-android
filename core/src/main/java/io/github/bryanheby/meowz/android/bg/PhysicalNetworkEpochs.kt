package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Value snapshots only. Do not log addresses or Private DNS identifiers. */
internal data class UnderlayLinks(
    val egress: Egress,
    val dns: Dns,
) {
    data class Egress(val interfaceName: String?, val addresses: Set<String>, val routes: Set<String>)
    data class Dns(val servers: List<String>, val privateActive: Boolean, val privateName: String?, val domains: String?)
}

internal enum class UnderlayChange { Unchanged, Initial, Lost, DnsOnly, Egress }

/** Splits name resolution changes from egress changes and owns the direct-DNS reply generation. */
internal class PhysicalNetworkEpochs<N : Any>(
    private val onEgressChanged: (N, Long) -> Boolean = { _, _ -> true },
    private val onPathPublished: () -> Unit = {},
    private val publishRevision: (Long, Boolean) -> Boolean = { _, _ -> true },
) {
    data class Path<N>(val network: N, val egressEpoch: Long, val dnsEpoch: Long, private val owner: Any)
    data class EgressPath<N>(val network: N, val egressEpoch: Long, private val owner: Any)

    private val owner = Any()
    private var link: UnderlayLinks? = null
    @Volatile
    var observedNetwork: N? = null
        private set
    private var egressEpoch = 0L
    @Volatile var proxyEgressEpoch = 0L
        private set
    @Volatile private var publishedEgressPath: EgressPath<N>? = null
    @Volatile var dnsEpoch = 0L
        private set
    private var selected = false
    private var egressResetPending = false
    private var retired = false

    private val availability = MutableStateFlow<Path<N>?>(null)
    val current get() = availability.value

    fun currentEgressPath(): EgressPath<N>? = publishedEgressPath
    fun isCurrentEgressPath(path: EgressPath<N>): Boolean = publishedEgressPath == path

    suspend fun awaitCurrent(timeoutMillis: Long): Path<N>? =
        withTimeoutOrNull(timeoutMillis) { availability.filterNotNull().first() }

    /** An active recovery may recheck a refused native publication even if
     * Android has no new network event to deliver. No candidate is invented. */
    @Synchronized
    fun retryPending() {
        if (!retired && current == null) observedNetwork?.let(::publish)
    }

    /** Stop accepting old answers as soon as another handle is announced. */
    @Synchronized
    fun selecting(network: N) {
        if (observedNetwork != network) select(null)
    }

    @Synchronized
    fun select(network: N?): UnderlayChange {
        if (retired) return UnderlayChange.Unchanged
        if (network == observedNetwork) {
            if (network != null && current == null) publish(network)
            return UnderlayChange.Unchanged
        }
        observedNetwork = network
        link = null
        egressEpoch++
        val first = !selected
        // An egress transition is only ready once both native generations
        // have advanced. Do not let a new packet queue see half a transition.
        if (network != null && !first) egressResetPending = true
        if (network != null) selected = true
        publish(network)
        if (network == null) return UnderlayChange.Lost
        return if (first) UnderlayChange.Initial else UnderlayChange.Egress
    }

    @Synchronized
    fun update(network: N, value: UnderlayLinks): UnderlayChange {
        if (retired || network != observedNetwork) return UnderlayChange.Unchanged
        val previous = link
        link = value
        // The first LinkProperties payload seeds this path; an empty DNS
        // list is a real value, not a reason to ignore later recovery.
        if (previous == null || previous == value) {
            if (current == null) publish(network)
            return UnderlayChange.Unchanged
        }
        val changedEgress = previous.egress != value.egress
        if (changedEgress) {
            egressEpoch++
            egressResetPending = true
        }
        publish(network)
        return if (changedEgress) UnderlayChange.Egress else UnderlayChange.DnsOnly
    }

    private fun publish(network: N?) {
        // Native must accept this revision before it can see a reply on it.
        // Java DNS callbacks read current without taking this monitor. Fence
        // the old path before the synchronous native publication can block.
        // DNS-only refreshes keep the published egress path live unless the
        // revision publication itself is rejected.
        val egressChanging = network == null || egressResetPending || proxyEgressEpoch != egressEpoch
        if (egressChanging) {
            proxyEgressEpoch = 0L
            publishedEgressPath = null
        }
        availability.value = null
        val revision = ++dnsEpoch
        val accepted = publishRevision(revision, network != null)
        // A synchronous callback can reenter this monitor and publish a newer
        // network (or retire this run). Never overwrite its epochs on return.
        if (revision != dnsEpoch) return
        if (network != null && accepted) {
            // A refused publication preserves the pending reset for the next
            // accepted notice, even if its LinkProperties are identical.
            val reset = !egressResetPending || onEgressChanged(network, revision)
            if (revision != dnsEpoch) return
            if (reset) {
                egressResetPending = false
                proxyEgressEpoch = egressEpoch
                publishedEgressPath = EgressPath(network, egressEpoch, owner)
                availability.value = Path(network, egressEpoch, revision, owner)
            } else {
                proxyEgressEpoch = 0L
                publishedEgressPath = null
            }
        } else {
            proxyEgressEpoch = 0L
            publishedEgressPath = null
        }
        // Wake the packet owner after publication; waking before the reset can
        // leave a newly opened queue asleep on the previous generation.
        onPathPublished()
    }

    fun isCurrent(path: Path<N>): Boolean = path == current

    @Synchronized
    fun retire() {
        retired = true
        observedNetwork = null
        publish(null)
        link = null
    }
}
