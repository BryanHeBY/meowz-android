package io.github.bryanheby.meowz.android.preference

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.bg.ActiveConfig
import io.github.bryanheby.meowz.android.core.BuildConfig
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.database.PrivateDatabase
import io.github.bryanheby.meowz.android.repo.ConfigValidator
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Two reviewed calls from MeowZ's own enrollment UI, not from Binder, an
 * external Intent, a subscription, the RustTier screens, or imported YAML.
 * Preparing is read-only; approving is allowed only on the original displayed
 * proposal, while the selected profile and physical Android Network still match.
 * This does not start the VPN or claim controller-authorized addresses.
 */
object RustTierPrivateEnrollment {
    class Proposal internal constructor(
        val profileTitle: String,
        val networkId: String,
        val privateCidrs: List<String>,
    )
    enum class PrepareReason {
        SdkUnavailable, InvalidScope, NoProfile, InvalidProfile, ProfileChanged,
        VpnIsDefault, PhysicalNetworkUnavailable, ConsentUnavailable,
    }
    class PrepareRejected(val reason: PrepareReason) : IllegalStateException()

    enum class Approval {
        Saved, Stale, Expired, ProfileChanged, PhysicalNetworkChanged, ConsentChanged,
        Unavailable, StorageFailure,
    }

    private class Candidate(val selection: Selection, val yaml: String)
    private data class Selection(val id: Long, val digest: String, val title: String)
    private data class Physical(val network: Network, val link: LinkSeal)
    private data class LinkSeal(
        val interfaceName: String?,
        val addresses: List<String>,
        val routes: List<String>,
        val dns: List<String>,
        val domains: String?,
        val mtu: Int?,
        val privateDns: Pair<Boolean, String?>?,
    )
    private data class Pending(
        val presentation: Proposal,
        val selection: Selection,
        val scope: Pair<String, List<String>>,
        val previous: RustTierPrivateConsentStore.Saved,
        val witness: PhysicalWitness,
    )
    private const val REVIEW_TTL_MS = 120_000L
    private val changes = Mutex()
    private var pending: Pending? = null

    suspend fun prepare(context: Context, networkId: String, privateCidrs: List<String>): Proposal =
        withContext(Dispatchers.IO) {
            changes.withLock {
                pending?.witness?.close()
                pending = null
                if (!available()) throw PrepareRejected(PrepareReason.SdkUnavailable)
                val scope = try {
                    RustTierPrivateConsentStore.reviewableScope(networkId, privateCidrs)
                } catch (_: IllegalArgumentException) {
                    throw PrepareRejected(PrepareReason.InvalidScope)
                }
                val candidate = PrivateDatabase.withProfileTransaction { selectedCandidate() }
                    ?: throw PrepareRejected(PrepareReason.NoProfile)
                if (candidate.yaml.isBlank() || ConfigValidator().validateStructure(candidate.yaml) != null) {
                    throw PrepareRejected(PrepareReason.InvalidProfile)
                }
                val selection = candidate.selection
                if (PrivateDatabase.withProfileTransaction { selected() } != selection) {
                    throw PrepareRejected(PrepareReason.ProfileChanged)
                }
                val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?: throw PrepareRejected(PrepareReason.PhysicalNetworkUnavailable)
                val path = physicalForReview(manager)
                val witness = try {
                    PhysicalWitness(manager, path)
                } catch (_: RuntimeException) {
                    throw PrepareRejected(PrepareReason.PhysicalNetworkUnavailable)
                }
                val previous = try {
                    RustTierPrivateConsentStore.default.load()
                        .takeUnless { it == RustTierPrivateConsentStore.Saved.Invalid }
                        ?: throw PrepareRejected(PrepareReason.ConsentUnavailable)
                } catch (_: RuntimeException) {
                    witness.close()
                    throw PrepareRejected(PrepareReason.ConsentUnavailable)
                }
                val presentation = Proposal(selection.title, scope.first, scope.second)
                pending = Pending(presentation, selection, scope, previous, witness)
                presentation
            }
        }

    suspend fun approve(proposal: Proposal): Approval = withContext(Dispatchers.IO) {
        changes.withLock {
            val review = pending?.takeIf { it.presentation === proposal } ?: return@withLock Approval.Stale
            // One click, one result; a stale or interrupted process must show
            // another review rather than reproducing a previous grant.
            pending = null
            try {
                if (!available()) return@withLock Approval.Unavailable
                val store = RustTierPrivateConsentStore.default
                PrivateDatabase.withProfileTransaction {
                    val actual = selected()
                    if (actual == null || actual != review.selection) return@withProfileTransaction Approval.ProfileChanged
                    synchronized(store) {
                        if (store.load() != review.previous) return@synchronized Approval.ConsentChanged
                        review.witness.confirm {
                            store.approve(actual.id, actual.digest, review.scope.first, review.scope.second)
                            Approval.Saved
                        }
                    }
                }
            } catch (_: IOException) {
                Approval.StorageFailure
            } catch (_: SecurityException) {
                Approval.Unavailable
            } finally {
                review.witness.close()
            }
        }
    }

    suspend fun cancel(proposal: Proposal) = changes.withLock {
        val review = pending?.takeIf { it.presentation === proposal } ?: return@withLock
        pending = null
        review.witness.close()
    }

    private fun available() = BuildConfig.RUSTTIER_PRIVATE_TRIAL && !BuildConfig.ZEROTIER &&
        runCatching { MeowzAndroidCore.nativeRustTierPrivateTrialAbi() == 1 }.getOrDefault(false)

    /** Same source of truth as the actual VpnService/BaseService engine selection. */
    private fun selected(): Selection? = selectedCandidate()?.selection

    private fun selectedCandidate(): Candidate? {
        val profile = Core.currentProfile ?: return null
        val config = ActiveConfig.of(profile)?.takeIf { it.profileId > 0 } ?: return null
        val name = profile.name.filterNot(Char::isISOControl).trim().take(128)
        return Candidate(Selection(config.profileId, RustTierPrivateConsentStore.selectionDigest(config.yaml), name), config.yaml)
    }

    private fun physicalForReview(manager: ConnectivityManager): Physical {
        val current = manager.activeNetwork ?: throw PrepareRejected(PrepareReason.PhysicalNetworkUnavailable)
        val capabilities = manager.getNetworkCapabilities(current)
            ?: throw PrepareRejected(PrepareReason.PhysicalNetworkUnavailable)
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            throw PrepareRejected(PrepareReason.VpnIsDefault)
        }
        if (!isPhysical(capabilities)) throw PrepareRejected(PrepareReason.PhysicalNetworkUnavailable)
        return physical(manager)?.takeIf { it.network == current }
            ?: throw PrepareRejected(PrepareReason.PhysicalNetworkUnavailable)
    }

    private fun physical(manager: ConnectivityManager): Physical? {
        val current = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(current) ?: return null
        if (!isPhysical(capabilities)) return null
        val link = manager.getLinkProperties(current) ?: return null
        return if (manager.activeNetwork == current) Physical(current, linkSeal(link)) else null
    }

    // The LinkProperties copy constructor is platform-private. Store read-only
    // canonical values from the public SDK; do not retain a mutable framework
    // object. Route/address order is immaterial; resolver order is not.
    private fun linkSeal(link: LinkProperties) = LinkSeal(
        interfaceName = link.interfaceName,
        addresses = link.linkAddresses.map { it.toString() }.sorted(),
        routes = link.routes.map { it.toString() }.sorted(),
        dns = link.dnsServers.map { it.hostAddress.orEmpty() },
        domains = link.domains,
        mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) link.mtu else null,
        privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            link.isPrivateDnsActive to link.privateDnsServerName else null,
    )

    private fun isPhysical(capabilities: NetworkCapabilities) =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    /** No DNS queries or protected sockets: watch the physical selection only until the review expires. */
    private class PhysicalWitness(private val manager: ConnectivityManager, private val expected: Physical) :
        ConnectivityManager.NetworkCallback(), AutoCloseable {
        private val mutex = Any()
        private val handler = Handler(Looper.getMainLooper())
        private val expiry = SystemClock.elapsedRealtime() + REVIEW_TTL_MS
        private val expire = Runnable { close() }
        private var closed = false
        private var changed = false

        init {
            manager.registerDefaultNetworkCallback(this)
            if (!handler.postDelayed(expire, REVIEW_TTL_MS)) close()
        }

        override fun onAvailable(network: Network) = note(network != expected.network)
        override fun onLost(network: Network) = note(network == expected.network)
        override fun onUnavailable() = note(true)
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            note(network != expected.network || !isPhysical(capabilities))
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            note(network != expected.network || linkSeal(linkProperties) != expected.link)

        private fun note(invalidated: Boolean) {
            if (invalidated) synchronized(mutex) { changed = true }
        }

        fun confirm(write: () -> Approval): Approval = synchronized(mutex) {
            if (closed || SystemClock.elapsedRealtime() >= expiry) return@synchronized Approval.Expired
            if (changed || physical(manager) != expected) return@synchronized Approval.PhysicalNetworkChanged
            write()
        }

        override fun close() {
            val needsUnregister = synchronized(mutex) {
                if (closed) false else { closed = true; true }
            }
            if (needsUnregister) {
                handler.removeCallbacks(expire)
                runCatching { manager.unregisterNetworkCallback(this) }
            }
        }
    }
}
