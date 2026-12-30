package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.RustTierPrivateConsentStore

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.core.BuildConfig
import io.github.bryanheby.meowz.android.aidl.VpnTunAddresses
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.diagnostics.FaultDiagnostics
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.diagnostics.FaultProcess
import io.github.bryanheby.meowz.android.diagnostics.ProxyQueueRecoveryEvent
import io.github.bryanheby.meowz.android.diagnostics.TunTransitionFailure
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.preference.TunAddressStore
import io.github.bryanheby.meowz.android.preference.activePhysicalTunCidrs
import io.github.bryanheby.meowz.android.preference.forgetNetwork
import io.github.bryanheby.meowz.android.repo.PerAppRepository
import io.github.bryanheby.meowz.android.repo.ProfileRepository
import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.repo.migrateLegacyRustTierRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.bryanheby.meowz.android.preference.MeowzRustTierPortSettings
import org.rusttier.android.HostedPhysicalLan
import org.rusttier.android.HostedPortForwardingControl
import timber.log.Timber
import java.net.InetAddress
import java.net.InetSocketAddress
import android.net.VpnService as BaseVpnService

class VpnService : BaseVpnService(), BaseService.Interface {
    companion object {
        // Android exposes one VPN interface for this process, not one per Service.
        private val tunChanges = Mutex()
        private const val VPN_MTU = 1500
        private const val ACTION_PROXY = "io.github.bryanheby.meowz.HOSTED_PROXY"
        private const val ACTION_PROXY_OFF = "io.github.bryanheby.meowz.HOSTED_PROXY_OFF"
        private const val ACTION_BOOT = "io.github.bryanheby.meowz.HOSTED_BOOT"
        private const val EXTRA_BOOT_PROXY = "bootProxy"
        private const val EXTRA_BOOT_RUST_TIER = "bootRustTier"
        private const val ACTION_JOIN = "io.github.bryanheby.meowz.HOSTED_JOIN"
        private const val ACTION_LEAVE = "io.github.bryanheby.meowz.HOSTED_LEAVE"
        private const val EXTRA_NETWORK = "hostedNetwork"
        private const val EXTRA_REVIEW_ID = "hostedReviewId"

        fun hasRustTierBootNetwork(context: Context): Boolean =
            BuildConfig.RUSTTIER_HOSTED && supportsHostedRoutes(Build.VERSION.SDK_INT) &&
                HostedBootRoutes(context).isAutoConnectReady()

        fun startOnBoot(context: Context, proxy: Boolean, rustTier: Boolean): Boolean {
            val hostedRt = rustTier && supportsHostedRoutes(Build.VERSION.SDK_INT)
            if (!proxy && !hostedRt) return false
            if (!BuildConfig.RUSTTIER_HOSTED) return proxy && start(context)
            return try {
                ContextCompat.startForegroundService(context, Intent(context, VpnService::class.java)
                    .setAction(ACTION_BOOT)
                    .putExtra(EXTRA_BOOT_PROXY, proxy)
                    .putExtra(EXTRA_BOOT_RUST_TIER, hostedRt)) != null
            } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }
        }

        fun startRustTier(context: Context, network: String, reviewId: String): Boolean =
            supportsHostedRoutes(Build.VERSION.SDK_INT) && submit(context, ACTION_JOIN, network, reviewId)
        fun leaveRustTier(context: Context): Boolean = submit(context, ACTION_LEAVE)
        fun stopProxy(context: Context): Boolean = submit(context, ACTION_PROXY_OFF)

        private fun submit(context: Context, action: String, network: String? = null, reviewId: String? = null): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, VpnService::class.java)
                .setAction(action).putExtra(EXTRA_NETWORK, network).putExtra(EXTRA_REVIEW_ID, reviewId)) != null
        } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }

        /** `android.os.Process.INVALID_UID`, a constant that only exists from API 29. */
        private const val INVALID_UID = -1

        /**
         * Starts the VPN. The caller must already hold VPN consent
         * ([android.net.VpnService.prepare] returned null); without it the
         * service just stops itself again.
         *
         * startForegroundService rather than startService, so callers that
         * are not on screen (a Quick Settings tile, the service restarting
         * itself) work too: an app holding VPN consent is exempt from the
         * background foreground-service start restriction, and the service
         * answers the call with startForeground() on every path. A background
         * caller with no such exemption gets an IllegalStateException
         * (ForegroundServiceStartNotAllowedException on Android 12+).
         *
         * False when the system could not launch the `:vpn` process for the
         * service: AMS reports any such failure as "Unable to start service
         * …: process is bad", thrown in the caller as a SecurityException.
         */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, VpnService::class.java).setAction(ACTION_PROXY))
            true
        } catch (e: SecurityException) {
            // Uncaught it took down the caller, the UI process (#119). The VPN
            // just stays Stopped; the caller tells the user. IllegalState keeps
            // propagating: the QS tile's activity fallback depends on it.
            Timber.w(e, "VpnService: start refused")
            false
        }
    }

    inner class NullConnectionException : NullPointerException(), BaseService.ExpectedException {
        override fun getLocalizedMessage() = "Reboot required"
    }

    override val data = BaseService.Data(this)
    override val tag: String get() = "MeowzAndroidVpnService"
    override fun createNotification(): ServiceNotification =
        ServiceNotification(this)

    private var conn: ParcelFileDescriptor? = null
    private var attachmentSequence = 0L
    // Serialize starts only. Off and permission revocation must still fence
    // the SDK immediately while an old reader is draining its replies.
    private val portStarts = Mutex()
    private var lastPortControl: HostedPortForwardingControl? = null
    @Volatile private var ownedAttachment = 0L
    @Volatile private var rustTierAttachmentOwner: RustTierColdStart.Prepared? = null
    private var tunPlan: TunPlan? = null
    @Volatile private var stockTunRecovery: StockTunRecovery? = null
    private var stockTunRecoveryBudget = StockTunRecovery.Budget()
    private var proxyForwarding = true
    private var stockForwardingRequest = 0L
    private var overlayApplyUnknown = false

    private var metered = false
    private var networkChanges: NetworkChangeRecorder? = null
    /** Keeps the declared underlying network current, below API 29 only. */
    private var underlying: DefaultNetwork? = null
    private val directNetwork: Network? get() = data.engineInstance?.physicalNetwork

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    /** Native worker stopped without a shutdown request. Do not forward exception text. */
    @androidx.annotation.Keep
    fun recordUnexpectedTunExit(attachment: Long, code: Int) {
        data.binder.launch {
            tunChanges.withLock {
                // A replaced or stopped attachment cannot shut down its successor.
                if (!BuildConfig.RUSTTIER_HOSTED) {
                    if (attachment == ownedAttachment && tunPlan != null &&
                        data.state in listOf(
                            io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting,
                            io.github.bryanheby.meowz.android.vpn.ServiceState.Connected,
                        )
                    ) {
                        FaultDiagnostics.record(FaultProcess.VPN, FaultKind.TUN_EXIT, code)
                        if (prepare(this@VpnService) != null) {
                            stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.vpn_permission_revoked))
                        } else {
                            recoverStockTun(attachment, checkNotNull(tunPlan))
                        }
                    }
                    return@withLock
                }
                val installed = active?.takeIf { it.mode.proxy } ?: return@withLock
                val ownerId = installed.queueGeneration ?: ownedAttachment
                if (attachment != ownerId || hostedPermissionRevoked.get() ||
                    data.state !in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting, io.github.bryanheby.meowz.android.vpn.ServiceState.Connected)
                ) return@withLock
                FaultDiagnostics.record(FaultProcess.VPN, FaultKind.TUN_EXIT, code)
                recoverHostedProxyQueue(attachment)
            }
        }
    }

    override fun onRevoke() {
        stockTunRecovery = null
        if (BuildConfig.RUSTTIER_HOSTED) {
            hostedPermissionRevoked.set(true)
            data.binder.launch(Dispatchers.Main.immediate) {
                stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.vpn_permission_revoked))
                publishModes()
            }
        } else stopRunner()
    }

    override suspend fun killProcesses(): Boolean = tunChanges.withLock {
        underlying?.stop()
        underlying = null
        networkChanges?.stop()
        networkChanges = null
        if (BuildConfig.RUSTTIER_HOSTED) {
            synchronized(hostedObserverState) {
                hostedObserverGeneration++
                hostedPhysical.value = null
                lastHostedPhysical = null
            }
            hostedNetworkObserver?.stop()
            hostedNetworkObserver = null
            cancelHostedLanRefresh()
            hostedReconnect = null
            hostedProxyRecovery = null
            proxyRecoveryBudget = HostedProxyQueueRecovery.Budget()
            if (!stopUnusedPreview() || hostedOwner?.stop() == false ||
                retiringInstallation?.routes?.owner?.stop() == false
            ) return@withLock false
            if (!super.killProcesses()) return@withLock false
            closeTun(retiringInstallation?.fd)
            retiringInstallation = null
            return@withLock true.also {
                closeTun(conn)
                ownedAttachment = 0L
                publishInstallation(null)
            }
        }
        if (!super.killProcesses()) return@withLock false
        stockTunRecovery = null
        stockTunRecoveryBudget = StockTunRecovery.Budget()
        ownedAttachment = 0L
        closeTun(conn)
        conn = null
        tunPlan = null
        overlayApplyUnknown = false
        proxyForwarding = true
        data.setForwarding(0)
        data.setTunAddresses(null)
        true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (BuildConfig.RUSTTIER_HOSTED) handleModeIntent(intent)
        return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
    }

    override suspend fun preInit() {
        if (BuildConfig.RUSTTIER_HOSTED) hostedPermissionRevoked.set(false)
        if (prepare(this) != null) {
            tunFailure(io.github.bryanheby.meowz.android.core.R.string.tun_start_permission)
        }
    }

    override suspend fun startProcesses() = tunChanges.withLock {
        if (BuildConfig.RUSTTIER_HOSTED) {
            if (supportsHostedRoutes(Build.VERSION.SDK_INT)) startHostedObserver()
            reconcileModes(modes.request)
            resumeHostedBoot()
            return@withLock
        }
        val engine = checkNotNull(data.engineInstance)
        if (engine.profile.url.isNotEmpty() && !data.startingReload) {
            startSelectedProxy(engine.profile, request = null)
        } else {
            try {
                engine.start(MeowzAndroidInstance.homeDir(this), this)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException || failure is DnsActivationException ||
                    !data.startingReload) throw failure
                throw ProxyStartupFailure(true, failure)
            }
        }
        startVpn()
    }

    private val modes = HostedModeCoordinator()
    private val hostedPermissionRevoked = java.util.concurrent.atomic.AtomicBoolean(false)
    private var hostedOwner: HostedVpnOwner? = null
    private var preview: HostedVpnOwner? = null
    private var active: HostedInstallation? = null
    private var failedProxyAttachment: Long? = null
    private var hostedProxyRecovery: HostedProxyQueueRecovery? = null
    private var proxyRecoveryBudget = HostedProxyQueueRecovery.Budget()
    private var retiringInstallation: HostedInstallation? = null
    private data class HostedPhysical(val network: Network, val links: android.net.LinkProperties)
    private val hostedPhysical = kotlinx.coroutines.flow.MutableStateFlow<HostedPhysical?>(null)
    @Volatile private var lastHostedPhysical: HostedPhysical? = null
    private var hostedNetworkObserver: DefaultNetwork? = null
    private val hostedObserverState = Any()
    private var hostedObserverGeneration = 0L
    private var hostedLanRefreshJob: kotlinx.coroutines.Job? = null
    private var runningHostedLanRefresh = false
    private var restartPreview = false
    private val hostedBootRoutes = if (BuildConfig.RUSTTIER_HOSTED) {
        lazy { HostedBootRoutes(this) }
    } else null
    private val bootRoutes get() = checkNotNull(hostedBootRoutes).value
    private var bootResumeRequested = false
    private var hostedReconnect: HostedRouteRecovery? = null
        set(value) {
            if (field === value) return
            field?.cancel()
            field = value
        }

    private data class HostedRoutes(val owner: HostedVpnOwner, val offer: org.rusttier.android.HostedRouteOffer)

    private data class HostedInstallation(
        val mode: HostedModeCoordinator.Mode,
        val plan: TunPlan,
        val fd: ParcelFileDescriptor,
        val routes: HostedRoutes?,
        val queueGeneration: Long?,
        val physical: HostedPhysical?,
        val physicalLan: HostedPhysicalLan,
        val appPolicy: HostedAppPolicy,
        val appCapture: HostedInventoryCapture,
    )

    private data class HostedTarget(
        val mode: HostedModeCoordinator.Mode,
        val plan: TunPlan,
        val routes: HostedRoutes?,
        val builder: Builder,
        val physical: HostedPhysical?,
        val physicalLan: HostedPhysicalLan,
        val appPolicy: HostedAppPolicy,
        val appCapture: HostedInventoryCapture,
    )

    private class HostedFailure(val channel: HostedModeCoordinator.Channel, val code: String) :
        IllegalStateException(code)

    /** Retain the exact descriptor and native owner until retirement is confirmed. */
    private class HostedRetirementPending(val installation: HostedInstallation) : IllegalStateException()

    override fun needsProxyProfile(): Boolean = !BuildConfig.RUSTTIER_HOSTED

    override fun onExplicitStop() {
        stockForwardingRequest++
        stockTunRecovery = null
        if (BuildConfig.RUSTTIER_HOSTED) {
            modes.revoke()
            bootResumeRequested = false
            cancelHostedLanRefresh()
            hostedReconnect = null
            hostedProxyRecovery = null
            preview?.invalidate()
            hostedOwner?.invalidate()
        }
    }

    override fun wantsStartAfterStop(): Boolean = BuildConfig.RUSTTIER_HOSTED &&
        modes.request.desired.hasTun && prepare(this) == null

    private fun handleModeIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_BOOT -> {
                if (intent.getBooleanExtra(EXTRA_BOOT_PROXY, false) && !modes.request.desired.proxy) {
                    modes.requestProxy(true)
                }
                bootResumeRequested = supportsHostedRoutes(Build.VERSION.SDK_INT) &&
                    intent.getBooleanExtra(EXTRA_BOOT_RUST_TIER, false) &&
                    modes.request.desired.rustTier == null
            }
            ACTION_PROXY -> modes.requestProxy(true)
            ACTION_PROXY_OFF -> modes.requestProxy(false)
            ACTION_JOIN -> {
                if (!supportsHostedRoutes(Build.VERSION.SDK_INT)) return
                val network = intent.getStringExtra(EXTRA_NETWORK)
                    ?.takeIf { it.length == 16 }?.toULongOrNull(16)?.takeIf { it != 0UL } ?: return
                val reviewId = intent.getStringExtra(EXTRA_REVIEW_ID)?.takeIf { it.length == 36 } ?: return
                // A later review gets a new offer. A repeated start for the
                // same review cannot replace its receipt while approval is in flight.
                if (modes.ownsReview(reviewId, network)) return
                bootResumeRequested = false
                hostedReconnect = null
                restartPreview = preview?.networkId == network
                modes.openReview(reviewId, network)
            }
            ACTION_LEAVE -> {
                bootResumeRequested = false
                hostedReconnect = null
                modes.review?.let { modes.closeReview(it.id, it.network) }
                modes.requestRustTier(null)
                // Fence a preview immediately, including leave and same-ID
                // reentry while the worker is waiting for the TUN lock.
                preview?.invalidate()
            }
            else -> return
        }
        publishModes()
        if (data.state in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connected, io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting)) enqueueModeChange()
    }

    private fun enqueueModeChange() {
        data.binder.launch(Dispatchers.Main.immediate) {
            tunChanges.withLock {
                if (data.state in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connected, io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting)) {
                    // Let the proxy finish separately so a bad profile cannot block RT.
                    if (!bootResumeRequested || modes.request.desired.proxy) reconcileModes(modes.request)
                    resumeHostedBoot()
                }
            }
        }
    }

    private suspend fun resumeHostedBoot() {
        if (!bootResumeRequested || hostedPermissionRevoked.get()) return
        val approval = withContext(Dispatchers.IO) {
            bootRoutes.autoConnectTarget()
        }
        // UI can cancel or change the pending RT request while storage is read.
        if (!bootResumeRequested || hostedPermissionRevoked.get()) return
        bootResumeRequested = false
        if (modes.request.desired.rustTier != null) return
        if (approval == null) {
            if (!modes.request.desired.hasTun) stopRunner()
            return
        }
        val recovery = HostedRouteRecovery(approval)
        hostedReconnect = recovery
        val request = modes.requestRustTier(recovery.network)
        progress(request, HostedModeCoordinator.Phase.AwaitingSignature)
        reconnectHostedUnderlay(recovery)
    }

    private fun startHostedObserver() {
        if (hostedNetworkObserver != null) return
        if (hostedPermissionRevoked.get() || prepare(this) != null) return
        val generation = synchronized(hostedObserverState) { ++hostedObserverGeneration }
        val observer = DefaultNetwork(
            this,
            onSelected = { announced ->
                synchronized(hostedObserverState) {
                    if (generation == hostedObserverGeneration && hostedPhysical.value?.network != announced) {
                        hostedPhysical.value = null
                    }
                }
            },
            backgroundCallbacks = true,
            onLinks = { network, links ->
                val next = HostedPhysical(network, links)
                val accepted = synchronized(hostedObserverState) {
                    if (generation != hostedObserverGeneration) false else {
                        hostedPhysical.value = next
                        lastHostedPhysical = next
                        true
                    }
                }
                if (accepted) {
                    data.binder.launch(Dispatchers.Main.immediate) {
                        tunChanges.withLock {
                            if (synchronized(hostedObserverState) { generation != hostedObserverGeneration }) return@withLock
                            val currentPath = hostedPhysical.value ?: return@withLock
                            val installed = active
                            if (installed?.mode?.proxy == true && installed.routes == null) {
                                if (sameHostedLan(installed.physicalLan, currentPath.links)) {
                                    active = installed.copy(physical = currentPath)
                                    cancelHostedLanRefresh()
                                } else {
                                    scheduleHostedLanRefresh(generation)
                                }
                            }
                        }
                    }
                }
            },
        ) { selected, caps ->
            if (selected == null || caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) synchronized(hostedObserverState) {
                if (generation == hostedObserverGeneration) hostedPhysical.value = null
            }
        }
        if (observer.start()) hostedNetworkObserver = observer
        else synchronized(hostedObserverState) {
            hostedObserverGeneration++
            hostedPhysical.value = null
            lastHostedPhysical = null
        }
    }

    private suspend fun startPreview(network: ULong, recoveryPath: HostedPhysical? = null): HostedVpnOwner {
        check(Build.VERSION.SDK_INT >= 33)
        // API 36 supplies these LinkProperties after the selected network's
        // ordered capabilities. A VPN default is never an underlay candidate.
        val path = recoveryPath ?: kotlinx.coroutines.withTimeoutOrNull(2_000) {
            hostedPhysical.filterNotNull().first()
        } ?: throw HostedFailure(HostedModeCoordinator.Channel.RustTier, "physical_unavailable")
        if (hostedPhysical.value != path) {
            throw HostedFailure(HostedModeCoordinator.Channel.RustTier, "physical_changed")
        }
        val physical = path.network
        val links = path.links
        val owner = HostedVpnOwner(
            this, connectivity, physical, links, network, ++attachmentSequence,
            runId = checkNotNull(data.lifecycle.runId),
            portTransportReady = ::scheduleHostedPortResume,
            routesChanged = ::applyReportedHostedRoutes,
            proxyRetired = ::refreshHostedProxyQueue,
        ) { stale, underlayChanged ->
            data.binder.launch(Dispatchers.Main.immediate) {
                tunChanges.withLock {
                    if (data.state !in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting, io.github.bryanheby.meowz.android.vpn.ServiceState.Connected)) return@withLock
                    if (hostedOwner !== stale && preview !== stale) return@withLock
                    val request = modes.request
                    val recovery = active?.routes?.takeIf {
                        underlayChanged && it.owner === stale && stale.networkId == request.desired.rustTier
                    }?.let { previous ->
                        HostedBootRoute.read(stale.networkId, previous.offer)?.let(::HostedRouteRecovery)
                    }
                    if (recovery != null) hostedReconnect = recovery
                    // Withdraw the fenced owner first, preserving the requested proxy mode.
                    val failure = reconcileModes(request, invalidated = stale)
                    if (recovery != null && failure == null) reconnectHostedUnderlay(recovery)
                    else if (recovery != null && hostedReconnect === recovery) hostedReconnect = null
                }
            }
        }
        preview = owner
        try {
            owner.start()
            return owner
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val changed = !owner.reviewUnderlayCurrent() || hostedPhysical.value != path
            val code = when {
                !stopUnusedPreview() -> "retirement_unconfirmed"
                changed -> "physical_changed"
                else -> "rt_start_failed"
            }
            throw HostedFailure(HostedModeCoordinator.Channel.RustTier, code)
        }
    }

    private fun applyReportedHostedRoutes(owner: HostedVpnOwner) {
        // SDK notifications may arrive on a native worker. The host only applies
        // that owner's current route offer to Android, under the shared TUN lock.
        data.binder.launch(Dispatchers.Main) {
            // Packet and route notifications share the native callback.
            // Combine a burst without delaying the TUN actor or polling the SDK.
            if (active?.routes?.owner === owner) kotlinx.coroutines.delay(64)
            tunChanges.withLock {
                owner.consumeRouteNotice()
                val request = modes.request
                if (request.desired.rustTier != owner.networkId || hostedReconnect != null ||
                    hostedPermissionRevoked.get() || data.state !in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting, io.github.bryanheby.meowz.android.vpn.ServiceState.Connected)
                ) return@withLock
                val installed = active?.routes
                if (preview !== owner && installed?.owner !== owner) return@withLock
                val offer = owner.currentRouteOffer() ?: return@withLock
                val path = owner.currentPhysicalPath() ?: return@withLock
                val refreshLan = installed?.owner === owner &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    active?.physicalLan != MeowzHostedTunRoutes.physicalLan(path.second)
                if (!refreshLan && installed != null && installed.owner === owner && installed.offer.key == offer.key) return@withLock
                if (reconcileModes(request, HostedRoutes(owner, offer), refreshHostedLan = refreshLan) == null &&
                    active?.routes?.owner === owner && active?.routes?.offer?.key == offer.key
                ) HostedBootRoute.read(owner.networkId, offer)?.let { bootRoutes.save(it, refreshOnly = true) }
            }
        }
    }

    private fun reconnectHostedUnderlay(recovery: HostedRouteRecovery) {
        data.binder.launch(Dispatchers.Main.immediate) {
            recovery.run(hostedPhysical, android.os.SystemClock::elapsedRealtime) { path, retirePreview ->
                tunChanges.withLock { advanceHostedReconnect(recovery, path, retirePreview) }
            }
        }
    }

    private fun currentHostedReconnect(recovery: HostedRouteRecovery): Boolean =
        hostedReconnect === recovery && modes.request.desired.rustTier == recovery.network &&
            !hostedPermissionRevoked.get() && modes.phase !in setOf(
                HostedModeCoordinator.Phase.Unknown, HostedModeCoordinator.Phase.Revoked,
            ) && data.state in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting, io.github.bryanheby.meowz.android.vpn.ServiceState.Connected)

    private suspend fun advanceHostedReconnect(
        recovery: HostedRouteRecovery,
        path: HostedPhysical,
        retirePreview: Boolean,
    ): Boolean {
        if (!currentHostedReconnect(recovery)) return true
        if (hostedPhysical.value != path) return false
        if (retirePreview) {
            if (stopUnusedPreview()) return false
            finishHostedReconnect(recovery, "retirement_unconfirmed")
            return true
        }
        val network = recovery.network
        val owner = preview?.takeIf { it.networkId == network && it.reviewUnderlayCurrent() } ?: run {
            if (!stopUnusedPreview()) {
                finishHostedReconnect(recovery, "retirement_unconfirmed")
                return true
            }
            try {
                startPreview(network, path)
            } catch (failure: HostedFailure) {
                if (failure.code == "physical_unavailable" || failure.code == "physical_changed") return false
                finishHostedReconnect(recovery, failure.code)
                return true
            }
        }
        val offer = owner.reconnectionOffer() ?: return false
        val fresh = HostedBootRoute.read(network, offer) ?: return false
        if (!recovery.approval.permits(fresh)) {
            finishHostedReconnect(recovery, "review_expired")
            return true
        }
        val failure = reconcileModes(modes.request, HostedRoutes(owner, offer))
        if (active?.routes?.owner === owner) {
            if (hostedReconnect === recovery) {
                hostedReconnect = null
                bootRoutes.save(fresh, refreshOnly = true)
            }
            return true
        }
        if (!currentHostedReconnect(recovery)) return true
        if (failure == null || failure.code in setOf("physical_changed", "review_expired")) return false
        finishHostedReconnect(recovery, failure.code)
        return true
    }

    private suspend fun finishHostedReconnect(recovery: HostedRouteRecovery, code: String) {
        if (!currentHostedReconnect(recovery)) return
        hostedReconnect = null
        val request = modes.request
        val retired = stopUnusedPreview()
        reject(request, HostedFailure(
            HostedModeCoordinator.Channel.RustTier, if (retired) code else "retirement_unconfirmed",
        ))
        if (!modes.request.desired.hasTun && active == null && retired) {
            stopRunner(msg = hostedAddressConflictMessage(code))
        }
    }

    private suspend fun stopUnusedPreview(keep: HostedVpnOwner? = null): Boolean {
        val old = preview ?: return true
        if (old === keep) return true
        if (!old.stop()) return false
        preview = null
        return true
    }

    private suspend fun prepareProxy(request: HostedModeCoordinator.Request, hotReload: Boolean) {
        if (data.engineInstance != null) return
        val profile = Core.currentProfile ?: throw HostedFailure(HostedModeCoordinator.Channel.Proxy, "select_profile")
        startSelectedProxy(profile, request, hotReload)
    }

    /** Both service paths validate the selected body and permit one recovery
     * from this subscription's last successful installation. Hot reload owns
     * its previous engine and settings and performs its own rollback. */
    private suspend fun startSelectedProxy(
        profile: ClashProfile,
        request: HostedModeCoordinator.Request?,
        hotReload: Boolean = false,
    ) {
        val validator = io.github.bryanheby.meowz.android.repo.ConfigValidator()
        val settings = io.github.bryanheby.meowz.android.preference.DnsSettingsStore.default.load().settings
        val wire = io.github.bryanheby.meowz.android.preference.ConfigurationOverrideStore.default
            .effective(profile.id).dnsWireOverride
        val directory = withContext(Dispatchers.IO) { MeowzAndroidInstance.prepareEngineHome(this@VpnService) }
        val repository = ProfileRepository()
        suspend fun valid(yaml: String) = validator.validateStructure(yaml) == null &&
            validator.validate(yaml, settings, wire) == null
        fun current(selected: ClashProfile): Boolean =
            (request == null || (modes.current(request) && !hostedPermissionRevoked.get())) &&
                prepare(this) == null && ActiveConfig.of(selected) == ActiveConfig.of(Core.currentProfile)
        try {
            startCheckedProxy(
                candidate = profile,
                validate = { valid(it.yamlContent) },
                current = ::current,
                start = { selected ->
                    // Publish the handle before calling native start so shutdown
                    // can always retire a partly initialized run.
                    val engine = MeowzAndroidInstance(selected)
                    data.engineInstance = engine
                    engine.start(directory, this)
                },
                retire = { retireUnusedEngine() },
                restore = { startupFailed ->
                    if (hotReload || profile.url.isEmpty()) null else {
                        val previous = profile.appliedYaml
                        if (previous.isEmpty() || previous == profile.yamlContent || !valid(previous)) {
                            repository.recordRejectedSubscription(profile, startupFailed)
                            null
                        } else if (!current(profile)) null
                        else repository.restoreAppliedSubscription(profile, startupFailed)
                    }
                },
            )
        } catch (failure: ProxyStartupFailure) {
            if (request == null) {
                val dns = failure.cause as? DnsActivationException
                if (dns != null) throw dns
                tunFailure(io.github.bryanheby.meowz.android.core.R.string.vpn_start_core_failed)
            }
            throw HostedFailure(HostedModeCoordinator.Channel.Proxy,
                if (failure.startupFailed) "proxy_preflight_failed" else "invalid_profile")
        } catch (failure: IllegalStateException) {
            if (failure is kotlinx.coroutines.CancellationException || request == null) throw failure
            throw HostedFailure(HostedModeCoordinator.Channel.Proxy, "profile_changed")
        }
    }

    override fun reloadIfChanged() {
        if (!BuildConfig.RUSTTIER_HOSTED) {
            super<BaseService.Interface>.reloadIfChanged()
            return
        }
        data.binder.launch(Dispatchers.Main.immediate) {
            tunChanges.withLock { reconcileProxyProfile() }
        }
    }

    /** A selected-profile update is another target of the sole TUN coordinator. */
    private suspend fun reconcileProxyProfile() {
        val previous = active?.takeIf { it.mode.proxy && modes.request.desired.proxy } ?: return
        val previousEngine = data.engineInstance ?: return
        val profile = Core.currentProfile ?: return
        val selected = ActiveConfig.of(profile)
        if (selected == previousEngine.activeConfig) return
        val request = modes.requestProxy(true)
        val settings = io.github.bryanheby.meowz.android.preference.DnsSettingsStore.default.load().settings
        val overrides = io.github.bryanheby.meowz.android.preference.ConfigurationOverrideStore.default
            .effective(profile.id)
        val validator = io.github.bryanheby.meowz.android.repo.ConfigValidator()
        val preflight = validator.validateStructure(profile.yamlContent)
            ?: validator.validate(profile.yamlContent, settings, overrides.dnsWireOverride)
        if (!modes.current(request) || !modes.request.desired.proxy ||
            selected != ActiveConfig.of(Core.currentProfile)
        ) return
        if (preflight != null) {
            io.github.bryanheby.meowz.android.repo.ProfileRepository().restoreRefusedFetch(profile, previousEngine.profile)
            reject(request, HostedFailure(HostedModeCoordinator.Channel.Proxy, "invalid_profile"))
            return
        }
        val keepRoutes = previous.routes
        if (keepRoutes != null && !verifiedRoute(keepRoutes)) return
        val interim = keepRoutes?.let {
            makeHostedTarget(previous.mode.copy(proxy = false), it, previous.plan, restoring = previous)
        }
        val handoffFailed = handOff(request, interim)
        if (handoffFailed != null) {
            if (handoffFailed.code != "superseded") reject(request, handoffFailed)
            return
        }
        if (!retireUnusedEngine()) {
            reject(request, HostedFailure(HostedModeCoordinator.Channel.Proxy, "retirement_unconfirmed"))
            return
        }
        if (!modes.current(request)) return
        val failed = reconcileModes(request, hotReload = true) ?: return
        // The native core can host only one proxy engine. Recover from the
        // already validated previous profile and its applied settings after
        // the replacement is conclusively retired. Never disturb retained RT.
        if (modes.request.generation != request.generation || active?.mode?.proxy == true ||
            data.engineInstance != null || hostedPermissionRevoked.get()
        ) return
        if (failed.code in setOf("invalid_profile", "proxy_preflight_failed")) {
            ProfileRepository().restoreRefusedFetch(
                profile, previousEngine.profile, startupFailed = failed.code == "proxy_preflight_failed",
            )
        }
        if (modes.request.generation != request.generation || hostedPermissionRevoked.get()) return
        val recovery = modes.requestProxy(true)
        val fallback = MeowzAndroidInstance(previousEngine.profile).also {
            it.appliedDns = previousEngine.appliedDns
            it.appliedOverride = previousEngine.appliedOverride
        }
        try {
            data.engineInstance = fallback
            fallback.start(MeowzAndroidInstance.homeDir(this), this)
            if (!modes.current(recovery)) {
                retireUnusedEngine()
                return
            }
            if (reconcileModes(recovery) == null && active?.mode?.proxy == true) reject(recovery, failed)
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            retireUnusedEngine()
            reject(recovery, HostedFailure(HostedModeCoordinator.Channel.Proxy, "recovery_failed"))
        }
    }

    private suspend fun retireUnusedEngine(): Boolean {
        if (active?.mode?.proxy == true) return true
        val engine = data.engineInstance ?: return true
        if (!engine.stop()) return false
        data.engineInstance = null
        return true
    }

    private fun verifiedRoute(routes: HostedRoutes): Boolean =
        routes.owner.reviewUnderlayCurrent() && routes.owner.isCurrentOffer(routes.offer)

    private fun cancelHostedLanRefresh() {
        hostedLanRefreshJob?.cancel()
        hostedLanRefreshJob = null
    }

    private fun isHostedLanRefreshCurrent(generation: Long): Boolean =
        synchronized(hostedObserverState) { generation == hostedObserverGeneration } &&
            hostedPhysical.value != null && !hostedPermissionRevoked.get() &&
            data.state in listOf(
                io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting,
                io.github.bryanheby.meowz.android.vpn.ServiceState.Connected,
            ) &&
            modes.request.desired.proxy && modes.request.desired.rustTier == null &&
            active?.routes == null

    private fun scheduleHostedLanRefresh(generation: Long) {
        cancelHostedLanRefresh()
        lateinit var job: kotlinx.coroutines.Job
        job = data.binder.launch(Dispatchers.Main.immediate) {
            try {
                HostedLanRefreshCoordinator().run(
                    isCurrent = { hostedLanRefreshJob === job && isHostedLanRefreshCurrent(generation) },
                    refresh = { isFinalAttempt ->
                        tunChanges.withLock {
                            if (hostedLanRefreshJob !== job || !isHostedLanRefreshCurrent(generation)) {
                                return@withLock HostedLanRefreshOutcome.Superseded
                            }
                            val latest = hostedPhysical.value ?: return@withLock HostedLanRefreshOutcome.Superseded
                            val current = active
                            if (current != null && current.routes == null && current.mode.proxy &&
                                sameHostedLan(current.physicalLan, latest.links) && hasInstalledReader(current)
                            ) {
                                active = current.copy(physical = latest)
                                return@withLock HostedLanRefreshOutcome.Applied
                            }
                            runningHostedLanRefresh = true
                            val failure = try {
                                reconcileModes(
                                    modes.request,
                                    refreshHostedLan = true,
                                    suppressTransientFailure = !isFinalAttempt,
                                    preserveHealthyRollback = true,
                                )
                            } finally {
                                runningHostedLanRefresh = false
                            }
                            val permissionGranted = !hostedPermissionRevoked.get() && prepare(this@VpnService) == null
                            when {
                                failure == null -> HostedLanRefreshOutcome.Applied
                                failure.code == "superseded" -> HostedLanRefreshOutcome.Superseded
                                isRetryableHostedLanFailure(failure.code, permissionGranted) ->
                                    HostedLanRefreshOutcome.RetryableFailed
                                else -> HostedLanRefreshOutcome.TerminalFailed
                            }
                        }
                    },
                )
            } finally {
                if (hostedLanRefreshJob === job) hostedLanRefreshJob = null
            }
        }
        hostedLanRefreshJob = job
    }

    private fun sameHostedLan(installed: HostedPhysicalLan, links: android.net.LinkProperties): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            installed == MeowzHostedTunRoutes.physicalLan(links)

    private fun makeHostedTarget(
        target: HostedModeCoordinator.Mode,
        routes: HostedRoutes?,
        existing: TunPlan? = active?.plan,
        restoring: HostedInstallation? = null,
    ): HostedTarget {
        val previous = restoring ?: active
        val plan = buildPlan(
            retainedProxy = when {
                !target.proxy -> VpnAppCapture.None
                previous?.mode?.proxy == true -> previous.appPolicy.configuredProxy
                else -> null
            },
            reconfiguring = existing != null,
            instance = data.engineInstance.takeIf { target.proxy },
            runningEnvelope = existing?.envelope,
        )
        check(target.hasTun && target.rustTier == routes?.owner?.networkId)
        val appPolicy = HostedAppPolicy.forTransition(
            savedProxy = plan.envelope.capture,
            enableProxy = target.proxy,
            enableRustTier = routes != null,
            retainedProxy = previous?.takeIf { it.mode.proxy && target.proxy }?.appPolicy,
            retainedRustTier = previous?.takeIf { routes != null && it.routes?.owner === routes.owner }?.appPolicy,
        ) {
            try {
                migrateLegacyRustTierRules(this).read().requirePolicy()
            } catch (_: Exception) {
                throw HostedFailure(HostedModeCoordinator.Channel.RustTier, "rusttier_app_rules_invalid")
            }
        }
        val appCapture = hostedInventoryCapture(appPolicy.proxy, appPolicy.rustTier, hostedAppInventory(this))
        fun captureSummary(capture: VpnAppCapture?): String = capture?.let {
            val mode = it.mode.takeIf { value -> value in setOf("all", "allow", "exclude") } ?: "unknown"
            "$mode:${it.packages.size}"
        } ?: "off"
        android.util.Log.i("MeowzSharedVpn", "effectiveCapture proxy=${captureSummary(appCapture.proxy)}" +
            " rt=${captureSummary(appCapture.rustTier)} direct=${appCapture.needsOrdinaryDirect}")
        appCapture.emptyScope()?.let { throw HostedFailure(it.channel, it.code) }
        // Public SDK direct forwarding is not yet available; retain the saved rules.
        if (appCapture.needsOrdinaryDirect) throw HostedFailure(
            if (active?.mode?.rustTier == target.rustTier && active?.mode?.proxy == false)
                HostedModeCoordinator.Channel.Proxy else HostedModeCoordinator.Channel.RustTier,
            "rusttier_app_rules_need_direct",
        )
        val candidate = plan.copy(envelope = plan.envelope.copy(capture = appCapture.platform))
        // During loss of a physical link keep the last known LAN exclusions;
        // the next delivered physical link refreshes them in this same coordinator.
        val physical = if (routes != null) {
            val path = routes.owner.currentPhysicalPath()
                ?: throw HostedFailure(HostedModeCoordinator.Channel.RustTier, "physical_changed")
            HostedPhysical(path.first, path.second)
        } else hostedPhysical.value ?: lastHostedPhysical
        val links = physical?.links
        val physicalLan = if (links != null && Build.VERSION.SDK_INT >= 33) {
            MeowzHostedTunRoutes.physicalLan(links)
        } else HostedPhysicalLan()
        val captureFailureChannel = if (routes == null || (target.proxy && !modes.actual.proxy)) {
            HostedModeCoordinator.Channel.Proxy
        } else HostedModeCoordinator.Channel.RustTier
        val builder = if (links == null || Build.VERSION.SDK_INT < 33) {
            check(routes == null)
            prepareTunBuilder(candidate, captureFailureChannel = captureFailureChannel)
        } else {
            val address = candidate.envelope.addresses
            val transport = VpnTransportAddresses(
                address.ipv4Cidr, address.ipv4Dns, address.ipv6Cidr.takeIf { candidate.envelope.ipv6 },
            )
            prepareTunBuilder(candidate, routes?.offer?.plan?.mtu ?: VPN_MTU, captureFailureChannel) {
                MeowzHostedTunRoutes.configure(
                    it, VpnChannelSelection(target.proxy, routes != null), transport,
                    physicalLan, routes?.offer,
                )
            }
        }
        return HostedTarget(target, candidate, routes, builder, physical, physicalLan, appPolicy, appCapture)
    }

    private fun progress(request: HostedModeCoordinator.Request, phase: HostedModeCoordinator.Phase) {
        modes.phase(request, phase)
        publishModes()
    }

    private fun publishModes(message: String? = null) {
        val next = modes.request
        val installed = modes.actual
        val readers = modes.readerMode(
            active?.mode,
            active?.let(::hasProxyReader) == true,
            active?.routes?.let { verifiedRoute(it) && it.owner.ownsInstalledReader(it.offer) } == true,
        )
        val proxyReader = readers.proxy
        val rtReader = readers.rustTier != null
        val policy = active?.takeIf {
            it.mode == installed && modes.installationGeneration != null &&
                modes.phase != HostedModeCoordinator.Phase.HandingOff && hasInstalledReader(it)
        }
        // Only a plan that actually resolved every selection represents the saved rule.
        // Package installation by itself cannot change the last established capture set.
        val proxyPolicy = policy?.takeIf { installed.proxy }?.let {
            it.appCapture.installedProxyFingerprint(it.appPolicy.configuredProxy)
        }
        val rustTierPolicy = policy?.takeIf { installed.rustTier != null }?.let {
            it.appCapture.installedRustTierFingerprint(it.appPolicy.configuredRustTier)
        }
        android.util.Log.i("MeowzSharedVpn", "generation=${next.generation} phase=${modes.phase}" +
            " desiredProxy=${next.desired.proxy} desiredRt=${next.desired.rustTier != null}" +
            " actualProxy=$proxyReader actualRt=$rtReader" +
            " proxyFailure=${modes.proxyFailure} rtFailure=${modes.rustTierFailure}" +
            " systemFailure=${modes.systemFailure} installGeneration=${modes.installationGeneration}" +
            " installationSequence=${modes.installationSequence} recovered=${modes.installationCameFromRecovery}")
        data.publishHostedRuntime(
            io.github.bryanheby.meowz.android.aidl.HostedVpnModeState(
                next.generation, next.desired.proxy, next.desired.rustTier != null,
                proxyReader, rtReader, modes.phase.name,
                modes.proxyFailure, modes.rustTierFailure, modes.installationGeneration, modes.systemFailure,
                modes.installationSequence, modes.installationCameFromRecovery,
                modes.review?.id, modes.review?.failure,
                proxyAppPolicy = proxyPolicy,
                rustTierAppPolicy = rustTierPolicy,
                recoveringRustTierNetwork = hostedReconnect?.network
                    ?.takeIf { it == next.desired.rustTier && installed.rustTier == null }
                    ?.toString(16)?.padStart(16, '0'),
                recoveringProxy = hostedProxyRecovery != null && next.desired.proxy && !proxyReader,
            ), message,
        )
    }

    private suspend fun publishInstallation(
        installed: HostedInstallation?,
        request: HostedModeCoordinator.Request = modes.request,
        recovery: Boolean = false,
    ): Boolean {
        val observed = installed?.mode ?: HostedModeCoordinator.Mode()
        if (installed != null && (hostedPermissionRevoked.get() || prepare(this) != null ||
                !hasInstalledReader(installed) || !installed.fd.fileDescriptor.valid())) return false
        if (!modes.installed(request, observed, recovery)) return false
        if (!runningHostedLanRefresh) cancelHostedLanRefresh()
        active = installed
        failedProxyAttachment = null
        hostedProxyRecovery = null
        proxyRecoveryBudget = HostedProxyQueueRecovery.Budget()
        conn = installed?.fd
        tunPlan = installed?.plan
        hostedOwner = installed?.routes?.owner
        data.setForwarding(
            (if (installed?.mode?.proxy == true) ForwardingControl.PROXY else 0) or
                (if (installed?.routes != null) ForwardingControl.OVERLAY else 0),
        )
        data.setTunAddresses(tunPlan?.envelope?.let {
            VpnTunAddresses(it.addresses.ipv4Cidr, it.addresses.ipv6Cidr.takeIf { _ -> it.ipv6 })
        })
        publishModes()
        if (installed?.mode?.proxy == true) rememberAppliedSubscription()
        return true
    }

    private suspend fun rememberAppliedSubscription() {
        val profile = data.engineInstance?.profile?.takeIf { it.url.isNotEmpty() } ?: return
        val recorded = try {
            ProfileRepository().recordAppliedSubscription(profile)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!recorded && data.engineInstance?.profile === profile) {
            val message = getString(io.github.bryanheby.meowz.android.core.R.string.vpn_applied_record_failed)
            data.activationNotice = message
            if (data.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) publishModes(message)
            Timber.w("Could not record the applied subscription")
        }
    }

    private fun scheduleHostedPortResume(
        owner: HostedVpnOwner,
        transport: HostedPortForwardingControl.Transport,
    ): Job = data.binder.launch(Dispatchers.Main.immediate) {
        portStarts.withLock {
            val control = owner.forwardingControl
            val sequence = tunChanges.withLock {
                // Attachment and publication share this lock. A reader can
                // announce its transport before publishInstallation has run.
                val installed = active?.routes ?: return@launch
                if (!isActive || installed.owner !== owner || hostedPermissionRevoked.get() ||
                    owner.currentPortPreferenceTransport() !== transport ||
                    modes.actual.rustTier != owner.networkId || !verifiedRoute(installed) ||
                    !owner.ownsInstalledReader(installed.offer)
                ) return@launch
                modes.installationSequence ?: return@launch
            }
            // Never wait for the old native reservation while holding tunChanges.
            val previous = lastPortControl
            val attached = owner.portBindings.attach(sequence, drained = {
                (previous == null || previous === control || previous.awaitRetirement(Long.MAX_VALUE)) &&
                    control.awaitRetirement(Long.MAX_VALUE)
            }, stillInstalled = {
                isActive && !hostedPermissionRevoked.get() && modes.installationSequence == sequence &&
                    active?.routes?.owner === owner && owner.currentPortPreferenceTransport() === transport
            })
            if (!attached) return@launch
            lastPortControl = control
            withContext(Dispatchers.IO) {
                val preferences = MeowzRustTierPortSettings.preferences
                val desired = preferences.load().desired ?: return@withContext
                if (desired.network != owner.networkId.toLong()) return@withContext
                val entrance = owner.portEntrance(desired.entrance) ?: return@withContext
                owner.portBindings.attempt(sequence, desired.configurationGeneration, entrance,
                    preferences::load, control::readback, confirmIdle = { control.awaitRetirement(0) }) { listener ->
                    val completed = kotlinx.coroutines.CompletableDeferred<String?>()
                    if (control.resumePersistent(listener, transport, preferences) { completed.complete(it) }) {
                        completed.await()
                    } else "stale_owner"
                }
            }
        }
    }

    private fun refreshHostedProxyQueue(owner: HostedVpnOwner, stale: MeowzHostedPacketActor.ProxyQueue) {
        data.binder.launch(Dispatchers.Main) {
            tunChanges.withLock {
                val installed = active ?: return@withLock
                if (installed.routes?.owner !== owner || installed.queueGeneration != stale.attachment ||
                    !modes.request.desired.proxy || hostedPermissionRevoked.get()
                ) return@withLock
                recoverHostedProxyQueue(stale.attachment)
            }
        }
    }

    /** Network notices can invalidate a queue without producing a packet-ready event. */
    internal fun hostedProxyPathChanged(engine: MeowzAndroidInstance) {
        if (!BuildConfig.RUSTTIER_HOSTED) return
        data.binder.launch(Dispatchers.Main) {
            if (data.engineInstance === engine) active?.routes?.owner?.wakeProxyQueue()
        }
    }

    private fun currentProxyRecovery(recovery: HostedProxyQueueRecovery, engine: MeowzAndroidInstance): Boolean =
        hostedProxyRecovery === recovery && data.engineInstance === engine &&
            active?.let { it.mode.proxy && (it.queueGeneration ?: ownedAttachment) == recovery.attachment } == true &&
            modes.request.desired.proxy && !hostedPermissionRevoked.get() && prepare(this) == null &&
            data.state in listOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting, io.github.bryanheby.meowz.android.vpn.ServiceState.Connected)

    /** The engine and the host receive independently ordered Android
     * notifications. Reuse a proxy-only TUN only on its actual current plan. */
    private fun canReuseDirectProxyTun(installed: HostedInstallation, network: Network): Boolean {
        if (!supportsHostedRoutes(Build.VERSION.SDK_INT)) return true
        val observed = hostedPhysical.value ?: return false
        if (observed.network != network || !sameHostedLan(installed.physicalLan, observed.links)) return false
        val links = getSystemService(ConnectivityManager::class.java).getLinkProperties(network) ?: return false
        return sameHostedLan(installed.physicalLan, links)
    }

    /** Called with tunChanges held. Deduplicate actor retirement and native exit notices. */
    private suspend fun recoverHostedProxyQueue(attachment: Long) {
        val installed = active?.takeIf { it.mode.proxy && (it.queueGeneration ?: ownedAttachment) == attachment } ?: return
        if (!modes.request.desired.proxy || hostedPermissionRevoked.get()) return
        if (hostedProxyRecovery?.handlesFailure(attachment, failedProxyAttachment) == true) return
        val engine = data.engineInstance ?: return handleStoppedProxyReader(attachment)
        val recovery = HostedProxyQueueRecovery(attachment, proxyRecoveryBudget)
        hostedProxyRecovery = recovery
        failedProxyAttachment = attachment
        data.setForwarding(if (installed.routes != null) ForwardingControl.OVERLAY else 0)
        publishModes()
        android.util.Log.i("MeowzSharedVpn", "Proxy queue recovery requested attachment=$attachment")
        FaultDiagnostics.record(FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Started.code)
        data.binder.launch(Dispatchers.Main) {
            try {
                val completed = recovery.run(
                    isCurrent = { currentProxyRecovery(recovery, engine) },
                    awaitPath = {
                        if (installed.routes == null && supportsHostedRoutes(Build.VERSION.SDK_INT) &&
                            hostedNetworkObserver == null && currentProxyRecovery(recovery, engine)
                        ) startHostedObserver()
                        engine.awaitRustTierPhysicalPath(1_000)?.takeIf {
                            // A changed physical LAN requires the normal TUN plan
                            // transaction, not a restart on an outdated plan.
                            installed.routes != null || canReuseDirectProxyTun(installed, it.network)
                        }?.let { resolved ->
                            engine.proxyEgressPath()?.takeIf {
                                it.network == resolved.network && it.egressEpoch == resolved.egressEpoch
                            }
                        }
                    },
                    currentPath = engine::proxyEgressPath,
                    replace = { path -> tunChanges.withLock { replaceHostedProxyQueue(recovery, engine, path) } },
                )
                if (!completed) tunChanges.withLock {
                    if (currentProxyRecovery(recovery, engine)) {
                        hostedProxyRecovery = null
                        android.util.Log.w("MeowzSharedVpn", "Proxy queue recovery exhausted on current underlay")
                        FaultDiagnostics.record(
                            FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Exhausted.code,
                        )
                        handleStoppedProxyReader(recovery.attachment)
                    }
                }
            } finally {
                if (hostedProxyRecovery === recovery) {
                    hostedProxyRecovery = null
                    publishModes()
                }
            }
        }
    }

    /** Retire exactly the recorded Core queue before any replacement. Do not rebind RT or TUN. */
    private suspend fun replaceHostedProxyQueue(
        recovery: HostedProxyQueueRecovery,
        engine: MeowzAndroidInstance,
        path: PhysicalNetworkEpochs.EgressPath<Network>,
    ): Boolean = withContext(kotlinx.coroutines.NonCancellable) {
        if (!currentProxyRecovery(recovery, engine)) return@withContext true
        val installed = checkNotNull(active)
        val owner = installed.routes?.owner
        if (!engine.isCurrentProxyEgressPath(path)) return@withContext false
        if (!withContext(Dispatchers.IO) { engine.stopTun2Socks(recovery.attachment) }) return@withContext false
        if (owner == null) {
            ownedAttachment = 0
            recovery.attachment = 0
            failedProxyAttachment = 0
        }
        if (!currentProxyRecovery(recovery, engine)) return@withContext true
        if (!engine.isCurrentProxyEgressPath(path)) return@withContext false

        if (owner == null) {
            if (!canReuseDirectProxyTun(installed, path.network)) return@withContext false
            val attached = try {
                attachTun(installed.fd, installed.plan)
                true
            } catch (_: Exception) {
                false
            }
            recovery.attachment = ownedAttachment
            failedProxyAttachment = ownedAttachment
            if (!attached || !currentProxyRecovery(recovery, engine) ||
                !engine.isCurrentProxyEgressPath(path) || !canReuseDirectProxyTun(installed, path.network) ||
                !engine.ownsTunAttachment(ownedAttachment)
            ) {
                if (stopTunAttachment()) {
                    recovery.attachment = 0
                    failedProxyAttachment = 0
                }
                return@withContext !currentProxyRecovery(recovery, engine)
            }
            failedProxyAttachment = null
            data.setForwarding(ForwardingControl.PROXY)
            publishModes()
            FaultDiagnostics.record(FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Restored.code)
            return@withContext true
        }

        val replacementId = ++attachmentSequence
        val replacement = withContext(Dispatchers.IO) {
            try {
                engine.hostedProxyQueue(
                    installed.plan.nativeConfig(proxyForwarding = true, hostedMtu = checkNotNull(installed.routes).offer.plan.mtu),
                    replacementId,
                )
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                null
            }
        }
        val staged = replacement != null && currentProxyRecovery(recovery, engine) &&
            engine.isCurrentProxyEgressPath(path) && replacement.isCurrent() &&
            engine.ownsTunAttachment(replacementId) && owner.replaceProxyQueue(replacement)
        val adopted = staged && replacement!!.awaitAdoption(2_000) == true &&
            currentProxyRecovery(recovery, engine) && engine.isCurrentProxyEgressPath(path) &&
            engine.ownsTunAttachment(replacementId) && owner.ownsProxyQueue(replacement)
        if (!adopted) {
            if (staged) owner.cancelProxyReplacement(checkNotNull(replacement))
            else replacement?.wake?.let { runCatching(it::close) }
            if (!withContext(Dispatchers.IO) { engine.stopTun2Socks(replacementId) }) {
                // The failed open may still own native resources. The next
                // attempt (or explicit Off) must retire this generation, never the old one.
                recovery.attachment = replacementId
                active = installed.copy(queueGeneration = replacementId)
                failedProxyAttachment = replacementId
            }
            return@withContext !currentProxyRecovery(recovery, engine)
        }
        active = installed.copy(queueGeneration = replacementId)
        recovery.attachment = replacementId
        failedProxyAttachment = null
        data.setForwarding(ForwardingControl.PROXY or ForwardingControl.OVERLAY)
        publishModes()
        android.util.Log.i("MeowzSharedVpn", "Proxy queue recovered attachment=$replacementId egressEpoch=${path.egressEpoch}")
        FaultDiagnostics.record(FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Restored.code)
        true
    }

    private suspend fun handleStoppedProxyReader(attachment: Long) {
        val installed = active?.takeIf { it.mode.proxy } ?: return
        if ((installed.queueGeneration ?: ownedAttachment) != attachment) return
        failedProxyAttachment = attachment
        data.setForwarding(if (installed.routes != null) ForwardingControl.OVERLAY else 0)
        val recovery = modes.requestProxy(false)
        publishModes()
        val failure = HostedFailure(HostedModeCoordinator.Channel.Proxy, "proxy_reader_stopped")
        if (reconcileModes(recovery) == null && modes.current(recovery)) reject(recovery, failure)
    }

    private fun hasProxyReader(installed: HostedInstallation): Boolean {
        val attachment = installed.queueGeneration ?: ownedAttachment
        return installed.mode.proxy && attachment > 0 && attachment != failedProxyAttachment &&
            data.engineInstance?.ownsTunAttachment(attachment) == true &&
            (installed.routes?.let { it.owner.ownsInstalledReader(it.offer) } ?: true)
    }

    private fun hasInstalledReader(installed: HostedInstallation): Boolean {
        if (installed.mode.proxy && !hasProxyReader(installed)) return false
        val routes = installed.routes
        if (routes == null) {
            return ownedAttachment > 0 && data.engineInstance?.ownsTunAttachment(ownedAttachment) == true
        }
        return verifiedRoute(routes) && routes.owner.ownsInstalledReader(routes.offer) &&
            (!installed.mode.proxy || installed.queueGeneration?.let {
                data.engineInstance?.ownsTunAttachment(it)
            } == true)
    }

    private fun reportUnconfirmedRetirement(unfinished: HostedInstallation) {
        retiringInstallation = unfinished
        modes.retirementUnconfirmed()
        FaultDiagnostics.record(
            FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED, TunTransitionFailure.RetirementUnconfirmed.code,
        )
        data.setForwarding(0)
        data.setTunAddresses(null)
        val issue = getString(io.github.bryanheby.meowz.android.core.R.string.notification_stop_unconfirmed)
        publishModes(issue)
        stopRunner(msg = issue)
    }

    private suspend fun releaseReader(installation: HostedInstallation): Boolean {
        val routes = installation.routes ?: return stopTunAttachment()
        if (!routes.owner.parkReader()) return false
        val queue = installation.queueGeneration ?: return true
        return withContext(Dispatchers.IO) { data.engineInstance?.stopTun2Socks(queue) == true }
    }

    private suspend fun attachTarget(
        target: HostedTarget,
        descriptor: ParcelFileDescriptor,
        replacedInterface: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): HostedInstallation {
        val routes = target.routes
        val policy = target.appPolicy
        // Builder accepts package names. Confirm the UID snapshot still matches
        // after establishment and before handing the descriptor to a reader.
        val resolved = hostedInventoryCapture(policy.proxy, policy.rustTier, hostedAppInventory(this))
        if (target.appCapture != resolved) throw HostedFailure(
            if (target.mode.proxy) HostedModeCoordinator.Channel.Proxy else HostedModeCoordinator.Channel.RustTier,
            "vpn_app_capture_unavailable",
        )
        if (routes == null) {
            val installation = HostedInstallation(
                target.mode, target.plan, descriptor, null, null, target.physical, target.physicalLan,
                target.appPolicy, target.appCapture,
            )
            try {
                attachTun(descriptor, target.plan)
            } catch (failure: Exception) {
                if (ownedAttachment > 0 && !stopTunAttachment()) throw HostedRetirementPending(installation)
                throw failure
            }
            if (!stillCurrent()) {
                if (!stopTunAttachment()) throw HostedRetirementPending(installation)
                throw HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
            }
            return installation
        }
        check(verifiedRoute(routes))
        val queueGeneration = (++attachmentSequence).takeIf { target.mode.proxy }
        val installation = HostedInstallation(
            target.mode, target.plan, descriptor, routes, queueGeneration, target.physical, target.physicalLan,
            target.appPolicy, target.appCapture,
        )
        var queue: MeowzHostedPacketActor.ProxyQueue? = null
        var attached = false
        try {
            queue = queueGeneration?.let {
                withContext(Dispatchers.IO) {
                    val engine = checkNotNull(data.engineInstance)
                    checkNotNull(engine.awaitRustTierPhysicalPath(2_000))
                    engine.hostedProxyQueue(
                        target.plan.nativeConfig(proxyForwarding = true, hostedMtu = routes.offer.plan.mtu), it,
                    )
                }
            }
            val addresses = target.plan.envelope.addresses
            val local = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.net.InetAddresses.parseNumericAddress(addresses.ipv4Address)
            } else {
                java.net.InetAddress.getByName(addresses.ipv4Address)
            }) as java.net.Inet4Address
            val problem = routes.owner.attach(
                routes.offer, descriptor, local, addresses.ipv4Prefix, queue, target.appPolicy, target.appCapture,
                replacedInterface, target.physicalLan, stillCurrent,
            )
            if (problem != null) throw HostedFailure(HostedModeCoordinator.Channel.RustTier, problem)
            if (queue != null && (queue.awaitAdoption(1_000) != true ||
                !routes.owner.ownsProxyQueue(queue) ||
                data.engineInstance?.ownsTunAttachment(queue.attachment) != true)
            ) throw HostedFailure(HostedModeCoordinator.Channel.Proxy, "proxy_reader_stopped")
            attached = true
            return installation
        } finally {
            if (!attached) {
                if (!routes.owner.parkReader()) throw HostedRetirementPending(installation)
                queue?.takeUnless { it.wakeOwnedByActor }?.wake?.let { runCatching(it::close) }
                if (queueGeneration != null &&
                    !withContext(Dispatchers.IO) { data.engineInstance?.stopTun2Socks(queueGeneration) == true }
                ) throw HostedRetirementPending(installation)
            }
        }
    }

    private suspend fun restoreInstallation(
        previous: HostedInstallation,
        descriptorRetained: Boolean,
        retainedOwner: HostedVpnOwner?,
    ) {
        val recoveryRequest = modes.request
        val latest = recoveryRequest.desired
        val routes = previous.routes?.takeIf {
            verifiedRoute(it) && latest.rustTier == it.owner.networkId
        }
        val targetMode = previous.mode.copy(
            proxy = previous.mode.proxy && latest.proxy,
            rustTier = routes?.owner?.networkId,
        )
        if (previous.routes != null && routes == null) {
            val owner = previous.routes.owner
            if (owner === retainedOwner && latest.rustTier == owner.networkId &&
                !hostedPermissionRevoked.get() && prepare(this) == null
            ) {
                preview = owner
            } else if (!owner.stop()) {
                reportUnconfirmedRetirement(previous)
                return
            }
        }
        if (!targetMode.hasTun || prepare(this) != null || hostedPermissionRevoked.get()) {
            if (routes != null && !routes.owner.stop()) {
                reportUnconfirmedRetirement(previous)
                return
            }
            closeTun(previous.fd)
            publishInstallation(null)
            return
        }
        val fallback = makeHostedTarget(targetMode, routes, previous.plan, restoring = previous)
        val fd = if (descriptorRetained && canKeepHostedTun(previous, fallback)) previous.fd else {
            closeTun(previous.fd)
            fallback.builder.establish() ?: error("VPN authorization changed")
        }
        try {
            val restored = attachTarget(fallback, fd) {
                modes.current(recoveryRequest) && !hostedPermissionRevoked.get() && prepare(this) == null
            }
            if (!publishInstallation(restored, recoveryRequest, recovery = true)) {
                if (!releaseReader(restored)) {
                    reportUnconfirmedRetirement(restored)
                    return
                }
                closeTun(fd)
                publishInstallation(null)
            }
        } catch (failure: HostedRetirementPending) {
            reportUnconfirmedRetirement(failure.installation)
        } catch (failure: Exception) {
            closeTun(fd)
            throw failure
        }
    }

    /** A new RT packet lease can use the existing Android interface if the
     * signed addresses, routes, and actual Android capture stay the same. */
    private fun canKeepHostedTun(previous: HostedInstallation, target: HostedTarget): Boolean {
        val old = previous.routes
        val next = target.routes
        return previous.fd === conn && previous.fd.fileDescriptor.valid() &&
            old?.owner === next?.owner && previous.mode == target.mode &&
            previous.plan.envelope == target.plan.envelope && previous.appCapture.sameBindings(target.appCapture) &&
            old?.offer?.plan == next?.offer?.plan && previous.physicalLan == target.physicalLan &&
            (old != null || previous.physical != null || Build.VERSION.SDK_INT < 33)
    }

    /** All eight edges use this one reader retirement, attach, and recovery path. */
    private suspend fun handOff(
        request: HostedModeCoordinator.Request,
        target: HostedTarget?,
    ): HostedFailure? = withContext(kotlinx.coroutines.NonCancellable) {
        val before = active
        if (retiringInstallation != null) {
            return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "retirement_unconfirmed")
        }
        if (!modes.current(request)) return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
        if (hostedPermissionRevoked.get() || prepare(this@VpnService) != null) {
            return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "android_vpn_permission")
        }
        if (target?.routes?.let { !verifiedRoute(it) } == true) {
            return@withContext HostedFailure(HostedModeCoordinator.Channel.RustTier, "review_expired")
        }
        val keepTun = before != null && target != null && canKeepHostedTun(before, target)
        val replacedInterface = before?.routes?.owner?.installedInterfaceName().takeUnless { keepTun }
        progress(request, HostedModeCoordinator.Phase.HandingOff)
        if (before != null && !releaseReader(before)) {
            reportUnconfirmedRetirement(before)
            return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "retirement_unconfirmed")
        }

        var replacement: ParcelFileDescriptor? = null
        var pendingInstallation: HostedInstallation? = null
        val retire = before?.routes?.owner?.takeIf { it !== target?.routes?.owner }
        try {
            if (!modes.current(request)) throw HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
            if (target?.routes?.let { !verifiedRoute(it) } == true) {
                throw HostedFailure(HostedModeCoordinator.Channel.RustTier, "review_expired")
            }
            if (target == null) {
                closeTun(before?.fd)
                publishInstallation(null)
            } else {
                val descriptor = if (keepTun) checkNotNull(before).fd else {
                    (target.builder.establish() ?: throw HostedFailure(
                        HostedModeCoordinator.Channel.System, "android_vpn_permission",
                    )).also { replacement = it }
                }
                val installed = attachTarget(target, descriptor, replacedInterface) {
                    modes.current(request) && !hostedPermissionRevoked.get() &&
                        prepare(this@VpnService) == null
                }
                // Publish only a current attachment. attachTarget checks
                // after its last suspension, before creating an RT reader.
                pendingInstallation = installed
                if (!publishInstallation(installed, request)) {
                    throw HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
                }
                if (!keepTun) closeTun(before?.fd)
                if (keepTun) {
                    val declared = underlyingNetworkDeclaration(
                        Build.VERSION.SDK_INT,
                        installed.routes?.owner?.currentPhysicalNetwork(),
                    )
                    setUnderlyingNetworks(declared?.toTypedArray())
                }
                if (preview === installed.routes?.owner) preview = null
            }
        } catch (error: Exception) {
            if (error is HostedRetirementPending) {
                reportUnconfirmedRetirement(error.installation)
                return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "retirement_unconfirmed")
            }
            val pending = pendingInstallation
            if (pending != null && !releaseReader(pending)) {
                reportUnconfirmedRetirement(pending)
                return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "retirement_unconfirmed")
            }
            closeTun(replacement)
            val pendingRoute = target?.routes
            val failure = when {
                error is HostedFailure -> error
                // Framework setup can fail while the SDK replaces the offer.
                // Treat it as superseded only when the same owner proves it.
                pendingRoute != null && pendingRoute.owner.awaitingFreshOffer(pendingRoute.offer) ->
                    HostedFailure(HostedModeCoordinator.Channel.RustTier, "review_expired")
                else -> {
                    val kind = error.javaClass.simpleName
                    val frame = error.stackTrace.firstOrNull()?.let { "${it.methodName}:${it.lineNumber}" }
                    android.util.Log.w("MeowzSharedVpn", "TUN installation failed kind=$kind frame=$frame")
                    HostedFailure(
                        if (target?.routes != null && before?.mode?.rustTier == null) HostedModeCoordinator.Channel.RustTier
                        else HostedModeCoordinator.Channel.Proxy, "route_install_failed",
                    )
                }
            }
            try {
                if (before != null && failure.code != "retirement_unconfirmed" &&
                    modes.phase != HostedModeCoordinator.Phase.Revoked
                ) {
                    val retryOwner = pendingRoute?.owner?.takeIf {
                        modes.current(request) && failure.awaitingRouteOffer(pendingRoute)
                    }
                    restoreInstallation(before, replacement == null, retryOwner)
                } else {
                    closeTun(before?.fd)
                    publishInstallation(null)
                }
            } catch (restoreError: Exception) {
                val kind = restoreError.javaClass.simpleName
                val code = (restoreError as? HostedFailure)?.code ?: "exception"
                android.util.Log.w("MeowzSharedVpn", "TUN rollback failed kind=$kind code=$code")
                if (before?.routes?.owner?.stop() == false) {
                    reportUnconfirmedRetirement(before)
                    return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "retirement_unconfirmed")
                }
                closeTun(before?.fd)
                publishInstallation(null)
                return@withContext HostedFailure(HostedModeCoordinator.Channel.System, "recovery_failed")
            }
            return@withContext failure
        }
        if (retire != null && !retire.stop()) {
            // Preserve the retired owner reference: no new control worker can
            // be started until retirement is verified.
            preview = retire
            return@withContext HostedFailure(HostedModeCoordinator.Channel.RustTier, "retirement_unconfirmed")
        }
        null
    }

    private fun HostedFailure.awaitingRouteOffer(route: HostedRoutes): Boolean =
        channel == HostedModeCoordinator.Channel.RustTier &&
            (code == "physical_changed" || code == "review_expired") &&
            route.owner.awaitingFreshOffer(route.offer)

    private suspend fun reconcileModes(
        request: HostedModeCoordinator.Request,
        approved: HostedRoutes? = null,
        invalidated: HostedVpnOwner? = null,
        refreshHostedLan: Boolean = false,
        idleStopMessage: String? = null,
        suppressTransientFailure: Boolean = false,
        preserveHealthyRollback: Boolean = false,
        hotReload: Boolean = false,
    ): HostedFailure? {
        if (!modes.current(request)) return HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
        if (hostedPermissionRevoked.get()) return HostedFailure(HostedModeCoordinator.Channel.System, "android_vpn_permission")
        if (supportsHostedRoutes(Build.VERSION.SDK_INT) && request.desired.hasTun && hostedNetworkObserver == null &&
            prepare(this) == null
        ) startHostedObserver()
        if (retiringInstallation != null) return reject(request, HostedFailure(
            HostedModeCoordinator.Channel.System, "retirement_unconfirmed",
        ))
        val desired = request.desired
        val existing = active?.routes?.takeIf { it.owner !== invalidated && verifiedRoute(it) }
        val routes = existing?.takeIf { it.owner.networkId == desired.rustTier } ?: approved
        if (existing != null && desired.rustTier != null && routes == null) {
            return reject(request, HostedFailure(HostedModeCoordinator.Channel.RustTier, "disconnect_before_network_change"))
        }
        if (invalidated != null && preview === invalidated) {
            if (!stopUnusedPreview()) return reject(request, HostedFailure(
                HostedModeCoordinator.Channel.RustTier, "retirement_unconfirmed",
            ))
        }
        if (desired.rustTier == null && !stopUnusedPreview()) return reject(request, HostedFailure(
            HostedModeCoordinator.Channel.RustTier, "retirement_unconfirmed",
        ))
        val waiting = desired.rustTier != null && routes == null
        // An invalidated RT owner cannot be replaced while its actor is still
        // installed. Withdraw it with the same transaction, keeping proxy on.
        val target = desired.copy(rustTier = routes?.owner?.networkId)
        try {
            if (desired.proxy) prepareProxy(request, hotReload)
            if (!modes.current(request) || hostedPermissionRevoked.get()) {
                retireUnusedEngine()
                return HostedFailure(HostedModeCoordinator.Channel.System,
                    if (hostedPermissionRevoked.get()) "android_vpn_permission" else "superseded")
            }
            val previous = active
            val hasReader = previous?.let(::hasInstalledReader) ?: false
            if ((refreshHostedLan && target.hasTun) || (previous?.mode ?: HostedModeCoordinator.Mode()) != target ||
                (target.rustTier != null && previous?.routes !== routes) || (target.hasTun && !hasReader)
            ) {
                val prepared = if (target.hasTun) makeHostedTarget(target, routes) else null
                val failure = handOff(request, prepared)
                if (failure != null) {
                    if (failure.code == "superseded") return failure
                    val healthyRollback = preserveHealthyRollback && failure.code != "retirement_unconfirmed" &&
                        modes.phase !in setOf(HostedModeCoordinator.Phase.Unknown, HostedModeCoordinator.Phase.Revoked) &&
                        active?.let { it.mode == request.desired && hasInstalledReader(it) } == true
                    if (healthyRollback) {
                        TunTransitionFailure.from(failure.code)?.let {
                            FaultDiagnostics.record(FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED, it.code)
                        }
                        progress(request, HostedModeCoordinator.Phase.Applied)
                        return failure
                    }
                    val permissionGranted = !hostedPermissionRevoked.get() && prepare(this) == null
                    if (suppressTransientFailure && isRetryableHostedLanFailure(failure.code, permissionGranted)) {
                        TunTransitionFailure.from(failure.code)?.let {
                            FaultDiagnostics.record(FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED, it.code)
                        }
                        return failure
                    }
                    retireUnusedEngine()
                    // Status callbacks can replace an offer while Android installs
                    // it. Keep the selected RT session and await its next offer.
                    if (approved != null && (preview === approved.owner || active?.routes?.owner === approved.owner) &&
                        modes.current(request) && failure.awaitingRouteOffer(approved)
                    ) {
                        progress(request, HostedModeCoordinator.Phase.AwaitingSignature)
                        return failure
                    }
                    return reject(request, failure)
                }
            }
            if (!retireUnusedEngine()) return reject(request, HostedFailure(
                HostedModeCoordinator.Channel.Proxy, "retirement_unconfirmed",
            ))
            if (!modes.current(request)) return HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
            if (hostedPermissionRevoked.get() || prepare(this) != null) {
                return HostedFailure(HostedModeCoordinator.Channel.System, "android_vpn_permission")
            }
            if (waiting) {
                val network = checkNotNull(desired.rustTier)
                if (hostedReconnect?.network == network) {
                    progress(request, HostedModeCoordinator.Phase.AwaitingSignature)
                    return null
                }
                if (restartPreview || preview?.networkId != network || preview?.reviewUnderlayCurrent() != true) {
                    restartPreview = false
                    if (!stopUnusedPreview()) return reject(request, HostedFailure(
                        HostedModeCoordinator.Channel.RustTier, "retirement_unconfirmed",
                    ))
                    if (invalidated != null) {
                        return reject(request, HostedFailure(HostedModeCoordinator.Channel.RustTier, "physical_changed"))
                    }
                    startPreview(network)
                }
                progress(request, HostedModeCoordinator.Phase.AwaitingSignature)
            } else {
                val live = hostedReaders()
                if (live != desired) return reject(request, HostedFailure(
                    HostedModeCoordinator.Channel.System, "reader_unavailable",
                ))
                modes.confirmExisting(request, live)
                progress(request, HostedModeCoordinator.Phase.Applied)
                if (!desired.hasTun && modes.current(request) && data.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) {
                    stopRunner(msg = idleStopMessage)
                }
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            if (!retireUnusedEngine()) return reject(request, HostedFailure(
                HostedModeCoordinator.Channel.Proxy, "retirement_unconfirmed",
            ))
            val cause = failure as? HostedFailure ?: classifyHostedPreflightFailure(
                conflictCode = (failure as? HostedRouteConflict)?.code,
                hasRustTierRoute = routes != null,
                hasApprovedOffer = approved != null,
                proxyChanging = target.proxy != modes.actual.proxy,
            ).let { HostedFailure(it.channel, it.code) }
            if (cause.code == "rusttier_address_lan_conflict" && modes.current(request) &&
                routes != null && active?.routes?.owner === routes.owner
            ) {
                // A new LAN can conflict with an RT address on the old TUN.
                // Withdraw that installation through the ordinary mode transition.
                val withoutRustTier = modes.requestRustTier(null)
                return reconcileModes(withoutRustTier, idleStopMessage = hostedAddressConflictMessage(cause.code))
                    ?: reject(withoutRustTier, cause)
            }
            val emptyScope = cause.code == "vpn_proxy_app_rules_empty" || cause.code == "rusttier_app_rules_empty"
            if ((emptyScope || cause.code == "vpn_app_capture_unavailable") &&
                modes.mustWithdrawBoth(request, cause.channel)
            ) {
                // Keep neither lane if the sole survivor cannot be installed.
                // The withdrawal must finish before reporting the survivor's failure.
                handOff(request, null)?.let { return reject(request, it) }
                if (!retireUnusedEngine()) return reject(request, HostedFailure(
                    HostedModeCoordinator.Channel.System, "retirement_unconfirmed",
                ))
                if (!modes.current(request)) return HostedFailure(HostedModeCoordinator.Channel.System, "superseded")
                val result = reject(request, cause)
                val message = getString(
                    if (BuildConfig.RUSTTIER_HOSTED && cause.channel != HostedModeCoordinator.Channel.Proxy)
                        io.github.bryanheby.meowz.android.core.R.string.vpn_stopped_rt_unavailable
                    else io.github.bryanheby.meowz.android.core.R.string.vpn_stopped_proxy_unavailable,
                )
                stopRunner(msg = message)
                return result
            }
            val rejected = reject(request, cause, retryableReview = approved != null && !emptyScope)
            val remaining = modes.request
            // A rejected empty scope must not prevent the other pending request
            // from progressing. A retained plan already serving it needs no handoff.
            if (emptyScope && remaining !== request && remaining.desired != request.desired &&
                remaining.desired.hasTun && remaining.desired != modes.actual
            ) {
                val retainedOffer = approved?.takeIf { it.owner.networkId == remaining.desired.rustTier }
                val companionFailure = reconcileModes(remaining, retainedOffer, invalidated, refreshHostedLan)
                if (cause.channel == HostedModeCoordinator.Channel.Proxy && retainedOffer != null &&
                    modes.actual.rustTier == retainedOffer.owner.networkId
                ) return companionFailure
            }
            return rejected
        }
        return null
    }

    private fun hostedAddressConflictMessage(code: String): String? =
        if (BuildConfig.RUSTTIER_HOSTED && code == "rusttier_address_lan_conflict")
            getString(io.github.bryanheby.meowz.android.core.R.string.vpn_rusttier_address_lan_conflict)
        else null

    private suspend fun reject(
        request: HostedModeCoordinator.Request,
        reason: HostedFailure,
        retryableReview: Boolean = false,
    ): HostedFailure {
        val review = modes.review?.takeIf {
            modes.current(request) && request.desired.rustTier == it.network &&
                modes.actual.rustTier != it.network && reason.channel != HostedModeCoordinator.Channel.Proxy
        }
        val failure = if (review != null && preview?.networkId == review.network && !stopUnusedPreview()) {
            HostedFailure(HostedModeCoordinator.Channel.RustTier, "retirement_unconfirmed")
        } else reason
        if (review != null && modes.ownsReview(review.id, review.network)) modes.failReview(request, failure.code)
        modes.reject(
            request, HostedModeCoordinator.Failure(failure.channel, failure.code),
            rollbackDesired = !retryableReview,
        )
        if (modes.current(request) || request.generation == modes.request.generation) {
            if (modes.phase != HostedModeCoordinator.Phase.Revoked &&
                !(modes.phase == HostedModeCoordinator.Phase.Unknown && failure.code == "retirement_unconfirmed")
            ) {
                TunTransitionFailure.from(failure.code)?.let {
                    FaultDiagnostics.record(FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED, it.code)
                }
            }
            val message = if (BuildConfig.RUSTTIER_HOSTED && failure.code == "rusttier_app_rules_need_direct") {
                getString(io.github.bryanheby.meowz.android.core.R.string.vpn_rusttier_app_rules_need_direct)
            } else if (BuildConfig.RUSTTIER_HOSTED && failure.code == "rusttier_app_rules_invalid") {
                getString(io.github.bryanheby.meowz.android.core.R.string.vpn_rusttier_app_rules_invalid)
            } else if (failure.code == "vpn_proxy_app_rules_invalid") {
                getString(io.github.bryanheby.meowz.android.core.R.string.vpn_proxy_app_rules_invalid)
            } else if (failure.code == "vpn_proxy_app_rules_empty") {
                getString(io.github.bryanheby.meowz.android.core.R.string.vpn_proxy_app_rules_empty)
            } else if (BuildConfig.RUSTTIER_HOSTED && failure.code == "rusttier_app_rules_empty") {
                getString(io.github.bryanheby.meowz.android.core.R.string.vpn_rusttier_app_rules_empty)
            } else if (failure.code == "vpn_app_capture_unavailable") {
                getString(io.github.bryanheby.meowz.android.core.R.string.vpn_app_capture_unavailable)
            } else if (failure.code == "rusttier_address_lan_conflict") {
                hostedAddressConflictMessage(failure.code)
            } else if (failure.code == "physical_lan_conflict") {
                getString(io.github.bryanheby.meowz.android.core.R.string.tun_start_overlap)
            } else if (failure.channel == HostedModeCoordinator.Channel.Proxy) {
                val resource = when (failure.code) {
                    "select_profile" -> io.github.bryanheby.meowz.android.core.R.string.vpn_start_select_profile
                    "proxy_reader_stopped" -> io.github.bryanheby.meowz.android.core.R.string.vpn_proxy_reader_stopped
                    "invalid_profile", "profile_changed", "proxy_preflight_failed" ->
                        io.github.bryanheby.meowz.android.core.R.string.vpn_start_core_failed
                    else -> io.github.bryanheby.meowz.android.core.R.string.tun_start_android
                }
                getString(resource)
            } else if (failure.channel == HostedModeCoordinator.Channel.System) {
                getString(if (failure.code == "retirement_unconfirmed")
                    io.github.bryanheby.meowz.android.core.R.string.notification_stop_unconfirmed
                    else io.github.bryanheby.meowz.android.core.R.string.tun_start_android)
            } else null
            publishModes(message)
        }
        return failure
    }

    private suspend fun removeHostedNetwork(network: ULong, attachment: Long, selection: Long, physical: Long): String {
        fun failure(code: String) = JSONObject().put("ok", false).put("error", code).toString()
        fun confirmed() = JSONObject().put("ok", true).put("generation", modes.request.generation).toString()
        if (data.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Stopping) return failure("retirement_unconfirmed")
        val generation = modes.request.generation
        val preferences = MeowzRustTierPortSettings.preferences
        val (boot, ports) = withContext(Dispatchers.IO) { bootRoutes.snapshot() to preferences.load() }
        if (modes.request.generation != generation || retiringInstallation != null) return failure("review_expired")
        if (boot.issue != null || ports.issue != null) return failure("preference_changed")
        suspend fun forget(): String {
            val removed = withContext(Dispatchers.IO) {
                bootRoutes.forget(network, boot) && preferences.forgetNetwork(network.toLong(), ports)
            }
            if (!removed) return failure("preference_changed")
            if (modes.request.desired.rustTier == network || preview?.networkId == network ||
                active?.routes?.owner?.networkId == network) return failure("review_expired")
            return confirmed()
        }
        val owner = listOfNotNull(active?.routes?.owner, preview).firstOrNull { it.networkId == network }
        val requested = modes.request.desired.rustTier == network
        if (owner == null && !requested && modes.actual.rustTier != network) {
            return forget()
        }
        // A recovery waiting for a physical network has no native owner to fence.
        // Only allow the ownerless UI command to remove that exact pending profile.
        val pendingRecovery = owner == null && requested && hostedReconnect?.network == network &&
            modes.actual.rustTier != network && retiringInstallation == null &&
            attachment == 0L && selection == 0L && physical == 0L
        val matchingOwner = owner != null && attachment == owner.generation &&
            selection == attachment && physical == attachment
        if (!pendingRecovery && !matchingOwner) {
            return failure("review_expired")
        }
        hostedReconnect = null
        val preserveProxy = modes.actual.proxy
        val request = modes.requestRustTier(null)
        val problem = reconcileModes(request)
        if (problem != null) return failure(problem.code)
        if ((!modes.current(request) && modes.phase != HostedModeCoordinator.Phase.Revoked) ||
            active?.routes?.owner?.networkId == network || preview?.networkId == network ||
            modes.actual.rustTier == network || owner?.isStopped() == false ||
            (preserveProxy && !modes.actual.proxy)
        ) return failure("retirement_unconfirmed")
        return forget()
    }

    private suspend fun cancelHostedReview(network: ULong, reviewId: String): String {
        fun failure(code: String) = JSONObject().put("ok", false).put("error", code).toString()
        fun done() = JSONObject().put("ok", true).toString()
        if (!modes.ownsReview(reviewId, network)) return failure("review_expired")
        // Closing the exact dialog of a committed approval is not a leave.
        if (active?.routes?.owner?.networkId == network && modes.actual.rustTier == network) {
            modes.closeReview(reviewId, network)
            publishModes()
            return done()
        }
        val problem = if (modes.request.desired.rustTier == network) {
            hostedReconnect = null
            val cancel = modes.requestRustTier(null)
            preview?.takeIf { it.networkId == network }?.invalidate()
            reconcileModes(cancel)
        } else if (preview?.networkId == network && !stopUnusedPreview()) {
            HostedFailure(HostedModeCoordinator.Channel.RustTier, "retirement_unconfirmed")
        } else null
        if (!modes.ownsReview(reviewId, network)) return failure("review_expired")
        if (problem != null || preview?.networkId == network || modes.request.desired.rustTier == network) {
            return failure(problem?.code ?: "retirement_unconfirmed")
        }
        modes.closeReview(reviewId, network)
        publishModes()
        return done()
    }

    private suspend fun hostedUiCommand(attachment: Long, selection: Long, physical: Long, command: String): String =
        tunChanges.withLock {
            fun failure(code: String) = JSONObject().put("ok", false).put("error", code).toString()
            if (command.length > 256) return@withLock failure("unsupported")
            val json = runCatching { JSONObject(command) }.getOrNull() ?: return@withLock failure("invalid_request")
            val op = json.optString("op")
            if (op == "RemoveHostedNetwork" || op == "CancelHostedReview") {
                val network = json.optString("network").takeIf { it.length == 16 &&
                    it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }
                }?.toULongOrNull(16)?.takeIf { it != 0UL } ?: return@withLock failure("invalid_request")
                return@withLock if (op == "RemoveHostedNetwork") {
                    removeHostedNetwork(network, attachment, selection, physical)
                } else {
                    cancelHostedReview(network, json.optString("reviewId"))
                }
            }
            if (json.optString("op") != "ApproveHostedRoutes") return@withLock failure("unsupported")
            val owner = preview ?: return@withLock failure("review_expired")
            val id = json.optString("reviewId")
            if (!modes.ownsReview(id, owner.networkId)) return@withLock failure("review_expired")
            if (attachment != selection || selection != physical || physical != owner.generation ||
                owner.networkId != modes.request.desired.rustTier
            ) return@withLock failure("review_expired")
            if (!owner.reviewUnderlayCurrent()) return@withLock failure("physical_changed")
            val offer = owner.approvedOffer(json.optLong("token")) ?: return@withLock failure("review_expired")
            val request = modes.request
            val problem = reconcileModes(request, HostedRoutes(owner, offer))
            if (problem == null && active?.routes?.owner === owner && modes.current(request) &&
                modes.ownsReview(id, owner.networkId)
            ) {
                HostedBootRoute.read(owner.networkId, offer)?.let { bootRoutes.save(it) }
                JSONObject().put("ok", true).put("installationSequence", modes.installationSequence).toString()
            } else failure(problem?.code ?: "review_expired")
        }

    override val isVpnService get() = true

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    /**
     * The uid of the app that owns one tunnelled flow, or
     * [INVALID_UID] when the system cannot tell (Android 9 and older
     * have no such query). Called over JNI from the FFI's owner.rs, on a
     * worker thread, for each new TCP connection and UDP session;
     * [localAddr] / [remoteAddr] are the app socket's raw IPv4 or IPv6
     * address bytes.
     */
    fun connectionOwnerUid(
        protocol: Int,
        localAddr: ByteArray,
        localPort: Int,
        remoteAddr: ByteArray,
        remotePort: Int,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return INVALID_UID
        return try {
            connectivity.getConnectionOwnerUid(
                protocol,
                InetSocketAddress(InetAddress.getByAddress(localAddr), localPort),
                InetSocketAddress(InetAddress.getByAddress(remoteAddr), remotePort),
            )
        } catch (_: Exception) {
            // Must not reach the native caller: SecurityException once this
            // service is no longer the active VPN, IllegalArgumentException for
            // a protocol the platform rejects.
            INVALID_UID
        }
    }

    /**
     * The first package installed under [uid], or null for uids no package
     * owns (root, system daemons). Called over JNI from the FFI's owner.rs,
     * which caches the answer per uid.
     */
    fun packageForUid(uid: Int): String? = packageManager.getPackagesForUid(uid)?.firstOrNull()

    @androidx.annotation.Keep
    fun packagesForOverlayUid(uid: Int): Array<String> =
        packageManager.getPackagesForUid(uid) ?: emptyArray()

    /** Protect only the explicit direct fallback, never routes under lockdown. */
    @androidx.annotation.Keep
    fun protectDirectSocket(fd: Int): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !isLockdownEnabled && protect(fd)

    /** System DNS on the physical network, including the platform's Private DNS. */
    @androidx.annotation.Keep
    fun resolveDirectDns(query: ByteArray, expectedRevision: Long): ByteArray? =
        resolvePhysicalDns(query, expectedRevision, direct = true)

    @androidx.annotation.Keep
    fun resolveCoreDns(query: ByteArray, expectedRevision: Long): ByteArray? =
        resolvePhysicalDns(query, expectedRevision, direct = false)

    @androidx.annotation.Keep
    fun resolveCoreHostname(host: String, expectedRevision: Long): Array<ByteArray>? {
        val owner = data.engineInstance ?: return null
        val path = owner.directDnsPath()?.takeIf { it.dnsEpoch == expectedRevision } ?: return null
        return runCatching {
            path.network.getAllByName(host).takeIf {
                data.engineInstance === owner && owner.isCurrentDirectDnsPath(path)
            }?.map { it.address }?.toTypedArray()
        }.getOrNull()
    }

    private fun resolvePhysicalDns(query: ByteArray, expectedRevision: Long, direct: Boolean): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || (direct && isLockdownEnabled)) return null
        if (query.size !in 12..4096) return null
        val owner = data.engineInstance ?: return null
        val path = owner.directDnsPath()?.takeIf { it.dnsEpoch == expectedRevision } ?: return null
        val network = path.network
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
        val signal = CancellationSignal()
        return PhysicalDnsQuery.resolve(
            isCurrent = {
                (!direct || !isLockdownEnabled) && data.engineInstance === owner && owner.isCurrentDirectDnsPath(path)
            },
            cancel = signal::cancel,
        ) { complete ->
            DnsResolver.getInstance().rawQuery(
                network, query, DnsResolver.FLAG_EMPTY, { it.run() }, signal,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        complete(answer)
                    }
                    override fun onError(error: DnsResolver.DnsException) {
                        complete(null)
                    }
                },
            )
        }
    }

    /**
     * Snapshot directly attached IPv4 networks before establishing our own VPN.
     * Default routes and the gateway's remote routes are not local subnets.
     */
    private fun overlayConfig(reconfiguring: Boolean): JSONObject {
        if (!BuildConfig.ZEROTIER) return JSONObject()
        val settings = OverlayPlatform.configText() ?: return JSONObject()
        val config = JSONObject(settings).apply { remove("saved_networks") }
        if (!config.optBoolean("enabled")) return config
        val network = directNetwork ?: connectivity.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        // Do not rebuild the local-LAN exclusions from the VPN itself if the
        // physical network has yet to be reported on a live session.
        check(!reconfiguring || capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
            "Physical network has not been identified"
        }
        val localRoutes = if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
            connectivity.getLinkProperties(network)?.localIpv4Cidrs().orEmpty()
        } else emptyList()
        return config.put("local_cidrs", JSONArray(localRoutes))
    }

    private fun rustTierColdGate(instance: MeowzAndroidInstance): RustTierColdStart.Gate? {
        val path = instance.directDnsPath() ?: return null
        val cap = connectivity.getNetworkCapabilities(path.network) ?: return null
        val ticket = instance.rustTierRunTicket() ?: return null
        return RustTierColdStart.Gate(
            instance.profile.id, instance.rustTierProfileDigest(), ticket, path.egressEpoch,
            cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
        )
    }

    private class TunStartupFailure(message: String) :
        IllegalStateException(message), BaseService.UserVisibleVpnFailure

    private fun tunFailure(message: Int): Nothing = throw TunStartupFailure(getString(message))

    private fun systemPortalLoginPackages(): Set<String> {
        val names = setOf("com.android.captiveportallogin", "com.google.android.captiveportallogin")
        return names.filterTo(mutableSetOf()) { name ->
            try {
                val app = packageManager.getApplicationInfo(name, 0)
                val system = android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                    android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                // Builder exclusions apply to the whole UID.
                val siblings = packageManager.getPackagesForUid(app.uid)
                app.flags and system != 0 && siblings != null && siblings.isNotEmpty() && siblings.all { it in names }
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }

    private fun buildPlan(
        reconfiguring: Boolean = false,
        retainedProxy: VpnAppCapture? = null,
        instance: MeowzAndroidInstance? = data.engineInstance,
        runningEnvelope: TunEnvelope? = if (reconfiguring) checkNotNull(tunPlan).envelope else null,
    ): TunPlan {
        // The trial never requests the legacy runtime, irrespective of
        // dormant build-time C ABI compatibility features.
        val overlayConfig = if (BuildConfig.RUSTTIER_HOSTED) JSONObject()
            else overlayConfig(reconfiguring)
        // A retained or inactive lane never depends on an unrelated draft.
        val clash = retainedProxy ?: try {
            PerAppRepository().read().let { VpnAppCapture.fromClash(it.mode, it.packages) }
        } catch (_: Exception) {
            if (BuildConfig.RUSTTIER_HOSTED) {
                throw HostedFailure(HostedModeCoordinator.Channel.Proxy, "vpn_proxy_app_rules_invalid")
            }
            tunFailure(io.github.bryanheby.meowz.android.core.R.string.vpn_proxy_app_rules_invalid)
        }
        val capture = if (overlayConfig.optBoolean("enabled")) {
            val mode = overlayConfig.getString("app_mode")
            require(mode in setOf("all", "allow", "exclude")) { "Invalid ZeroTier app policy" }
            val overlayPackages = overlayConfig.optJSONArray("packages")?.let { list ->
                (0 until list.length()).map { list.getString(it) }.toSet()
            }.orEmpty()
            val overlay = VpnAppCapture(mode, overlayPackages)
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                    (clash.mode == "all" && (overlay.mode == "all" ||
                        (overlay.mode == "exclude" && overlay.packages.isEmpty())))) {
                "Separate VPN app rules need Android 10 or later"
            }
            overlayConfig.put("clash_app_mode", clash.mode)
                .put("clash_packages", JSONArray(clash.packages))
            clash.union(overlay)
        } else {
            // A combined TUN must continue to serve the other lane's captures.
            clash.withPortalLoginBypass(
                !BuildConfig.RUSTTIER_HOSTED && instance?.appliedCaptivePortal?.enabled == true,
                ::systemPortalLoginPackages,
            )
        }

        val ipv6 = instance?.tunIpv6() == true
        // A saved edit applies only to a new connection, never while updating a
        // provider inside an existing session. The old SDK must retain its original defaults.
        val previous = runningEnvelope
        val addresses = selectTunAddresses(
            previous?.addresses,
            { TunAddressStore.default.load() },
            { MeowzAndroidCore.tunAddressPlanSupported },
        )
        if (addresses != TunAddressPlan.DEFAULT && previous?.ipv6 != ipv6) {
            val conflict = addresses.firstConflict(activePhysicalTunCidrs(), ipv6)
            if (conflict != null) tunFailure(io.github.bryanheby.meowz.android.core.R.string.tun_start_overlap)
        }
        return TunPlan(
            envelope = TunEnvelope(capture, ipv6, metered, addresses),
            overlayEnabled = overlayConfig.optBoolean("enabled"),
            overlayJson = overlayConfig.toString(),
            dnsHijacking = instance?.dnsHijacking == true,
        )
    }

    private fun establish(plan: TunPlan): ParcelFileDescriptor =
        prepareTunBuilder(plan).establish() ?: throw NullConnectionException()

    private fun prepareTunBuilder(
        plan: TunPlan,
        mtu: Int = VPN_MTU,
        captureFailureChannel: HostedModeCoordinator.Channel? = null,
        customize: ((Builder) -> Unit)? = null,
    ): Builder {
        val builder = Builder().setSession("MeowZ VPN").setMtu(mtu).setBlocking(false)
        if (customize != null) customize(builder) else {
            configureVpnIp(plan.envelope.ipv6, builder::addAddress, builder::addRoute, builder::addDnsServer, plan.envelope.addresses)
            if (BuildConfig.RUSTTIER_HOSTED && Build.VERSION.SDK_INT >= 33) {
                val physical = directNetwork ?: connectivity.activeNetwork
                val links = physical?.let(connectivity::getLinkProperties)
                if (physical != null && links != null && connectivity.getNetworkCapabilities(physical)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
                    links.routes.filter {
                        it.type == android.net.RouteInfo.RTN_UNICAST && it.`interface` == links.interfaceName &&
                            !it.hasGateway() && it.destination.prefixLength > 0
                    }.forEach { builder.excludeRoute(it.destination) }
                }
            }
        }
        for (scope in plan.rustTierPrivate?.grant?.scopes.orEmpty()) {
            val (address, mask) = scope.split('/', limit = 2)
            builder.addRoute(address, mask.toInt())
        }
        val capture = plan.envelope.capture
        if (capture.mode != "all") {
            var added = 0
            for (pkg in capture.packages) {
                try {
                    if (capture.mode == "allow") builder.addAllowedApplication(pkg)
                    else builder.addDisallowedApplication(pkg)
                    added++
                } catch (_: PackageManager.NameNotFoundException) {
                    if (captureFailureChannel != null) {
                        throw HostedFailure(captureFailureChannel, "vpn_app_capture_unavailable")
                    }
                } catch (failure: SecurityException) {
                    if (captureFailureChannel == null) throw failure
                    throw HostedFailure(captureFailureChannel, "vpn_app_capture_unavailable")
                }
            }
            // Android interprets an empty Builder allowlist as all apps.
            check(capture.mode != "allow" || added > 0) { "None of the selected VPN apps are installed" }
        }

        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(plan.envelope.metered)
        return builder
    }

    private fun closeTun(fd: ParcelFileDescriptor?) {
        if (fd == null) return
        try {
            fd.close()
        } catch (e: java.io.IOException) {
            Timber.w(e, "VPN interface close failed")
        }
    }

    private suspend fun attachTun(fd: ParcelFileDescriptor, plan: TunPlan) {
        val instance = checkNotNull(data.engineInstance)
        val nativeConfig = plan.nativeConfig(proxyForwarding)
        val attachment = ++attachmentSequence
        ownedAttachment = attachment
        rustTierAttachmentOwner = plan.rustTierPrivate
        try {
            withContext(Dispatchers.IO) {
                instance.startTun2Socks(this@VpnService, fd.fd, nativeConfig, attachment)
            }
        } catch (e: MeowzAndroidInstance.TunRetirementPending) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The JNI result may have completed before coroutine cancellation.
            throw e
        } catch (e: Exception) {
            rustTierAttachmentOwner = null
            ownedAttachment = 0L
            throw e
        }
    }

    // JNI only calls from the original private VPN owner and matching native
    // Run. It independently reopens the receipt from our app storage.
    @androidx.annotation.Keep
    fun rustTierPrivateOwnerContext(ticket: String, attachment: Long): String? {
        val prepared = rustTierAttachmentOwner ?: return null
        val owner = data.engineInstance ?: return null
        val path = rustTierColdGate(owner) ?: return null
        if (ownedAttachment != attachment || path.runId != ticket ||
            !prepared.isCurrent(RustTierPrivateConsentStore.default.load(), path)) return null
        return JSONObject().put("profile", path.profileId)
            .put("digest", path.selectionDigest)
            .put("physical_epoch", path.physicalEpoch).toString()
    }

    @androidx.annotation.Keep
    fun protectRustTierUnderlay(fd: Int, generation: Long, ticket: String): Boolean {
        val prepared = rustTierAttachmentOwner ?: return false
        val owner = data.engineInstance ?: return false
        val path = owner.directDnsPath() ?: return false
        if (owner.rustTierRunTicket() != ticket || path.egressEpoch != generation ||
            prepared.path.physicalEpoch != generation ||
            rustTierPrivateOwnerContext(ticket, ownedAttachment) == null) return false
        return runCatching {
            if (!protect(fd)) return false
            ParcelFileDescriptor.fromFd(fd).use { duplicate ->
                path.network.bindSocket(duplicate.fileDescriptor)
            }
            data.engineInstance === owner && owner.isCurrentDirectDnsPath(path)
        }.getOrDefault(false)
    }

    /** For an already validated signed Moon hostname; never use process DNS. */
    @androidx.annotation.Keep
    fun resolveRustTierUnderlay(host: String, generation: Long, ticket: String): Array<String>? {
        val prepared = rustTierAttachmentOwner ?: return null
        val owner = data.engineInstance ?: return null
        val physical = owner.directDnsPath() ?: return null
        val attachment = ownedAttachment
        val candidate = host.removeSuffix(".")
        if (candidate.length !in 1..253 || candidate.split('.').any { label ->
                label.length !in 1..63 || !label.first().isLetterOrDigit() || !label.last().isLetterOrDigit() ||
                    label.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-') }
            }
        ) return null
        fun stillCurrent() = ownedAttachment == attachment && rustTierAttachmentOwner === prepared &&
            data.engineInstance === owner && owner.rustTierRunTicket() == ticket &&
            physical.egressEpoch == generation && prepared.path.physicalEpoch == generation &&
            owner.isCurrentDirectDnsPath(physical) && rustTierPrivateOwnerContext(ticket, attachment) != null
        if (!stillCurrent()) return null
        val addresses = runCatching {
            physical.network.getAllByName(candidate).asSequence()
                .filterNot { it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .distinct().take(8).toList().toTypedArray()
        }.getOrNull() ?: return null
        return addresses.takeIf { it.isNotEmpty() && stillCurrent() }
    }

    override suspend fun currentRustTierTrialSnapshot(observePeers: Boolean): String? {
        if (BuildConfig.RUSTTIER_HOSTED) {
            val previewOwner = preview
            val attached = active?.routes?.owner
            val owner = previewOwner ?: attached
            val confirmed = modes.installationSequence.takeIf {
                owner != null && attached === owner && modes.actual.rustTier == owner.networkId
            }
            val status = owner?.snapshot(confirmed, observePeers)
            if ((preview ?: active?.routes?.owner) !== owner ||
                (confirmed != null && modes.installationSequence != confirmed)) return null
            val request = modes.request
            if (status != null && previewOwner?.networkId == request.desired.rustTier &&
                modes.phase in listOf(HostedModeCoordinator.Phase.AwaitingSignature, HostedModeCoordinator.Phase.AwaitingReview)
            ) {
                val awaiting = if (previewOwner?.review() == null) HostedModeCoordinator.Phase.AwaitingSignature
                    else HostedModeCoordinator.Phase.AwaitingReview
                if (modes.phase != awaiting) progress(request, awaiting)
            }
            return status
        }
        val prepared = rustTierAttachmentOwner ?: return null
        val id = ownedAttachment.takeIf { it > 0 } ?: return null
        val owner = data.engineInstance ?: return null
        val result = withContext(Dispatchers.IO) { owner.rustTierTrialSnapshot(id, observePeers) }
        if (ownedAttachment != id || data.engineInstance !== owner || rustTierAttachmentOwner !== prepared) return null
        val nativeResult = result?.takeIf { it.encodeToByteArray().size <= 256 * 1024 }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.takeIf {
                it.optString("backend") == "rusttier-one" &&
                    it.optString("sdkVersion") == OverlayBackendSelection.TRIAL_SDK_VERSION &&
                    it.optString("sdkSource") == OverlayBackendSelection.TRIAL_SDK_COMMIT
            }
        val proxy = if (tunPlan != null && proxyForwarding && owner.profile.id != 0L) ForwardingControl.PROXY else 0
        // Controller readiness is a data-plane indicator; a real pending or
        // denied connection still has an owner-visible SDK snapshot.
        val overlay = if (nativeResult?.optBoolean("controllerScopeReady") == true)
            ForwardingControl.OVERLAY else 0
        data.setForwarding(proxy or overlay)
        return nativeResult?.put("ownerAttachment", id)
            ?.put("ownerSelectionGeneration", prepared.grant.generation)
            ?.put("ownerPhysicalEpoch", prepared.path.physicalEpoch)
            ?.toString()
    }

    private suspend fun hostedManagementCommand(
        attachment: Long, selection: Long, physical: Long, command: JSONObject,
    ): String? {
        val op = command.optString("op")
        val diagnostic = op == "runHostedMoonDiagnostic" || op == "cancelHostedMoonDiagnostic"
        if (!diagnostic && op !in setOf("observePeers", "refreshPeers", "viewMoons", "updateMoons")) return null
        // Only look up the installed owner under the TUN lock. The native
        // worker receipt cannot hold up VPN transitions or revocation.
        val (owner, sequence) = tunChanges.withLock {
            val installed = active?.routes ?: return@withLock null
            val sequence = modes.installationSequence ?: return@withLock null
            if (!HostedPeerMoonManagement.matchesInstallation(command, diagnostic, sequence)) return@withLock null
            val owner = installed.owner.takeIf {
                it.generation == attachment && attachment == selection && selection == physical &&
                    modes.actual.rustTier == it.networkId &&
                    it.ownsInstalledReader(installed.offer) && it.reviewUnderlayCurrent()
            } ?: return@withLock null
            owner to sequence
        } ?: return HostedPeerMoonManagement.failure("stale_owner")
        if (op == "observePeers") {
            // Visibility is supplied by the normal polling Binder input. A
            // peer read has no persistent native subscription to release.
            return JSONObject().put("ok", true).put("value", JSONObject.NULL).toString()
        }
        return owner.runManagementCommand(op, command.opt("args"), sequence)
    }

    private suspend fun hostedPortPreferenceCommand(
        enable: Boolean,
        attachment: Long,
        selectionGeneration: Long,
        physicalEpoch: Long,
        arguments: JSONObject?,
    ): String {
        fun response(issue: String?): String = if (issue == null) JSONObject().put("ok", true).toString()
            else JSONObject().put("ok", false).put("error", issue).toString()

        fun integer(name: String): Long? = when (val raw = arguments?.opt(name)) {
            is Int -> raw.toLong()
            is Long -> raw
            else -> null
        }

        val revision = integer("preferenceRevision")?.takeIf { it >= 0 }
            ?: return response("invalid_request")
        if (!enable) {
            // Same-UID Off needs only the settings revision. The SDK fences
            // authorized work and saves Off, also when there is no RT owner.
            val installedOwner = tunChanges.withLock { active?.routes?.owner }
            val issue = HostedPortForwardingControl.disablePersistent(
                MeowzRustTierPortSettings.preferences, revision, installedOwner?.forwardingControl,
            )
            return response(issue)
        }

        val sequence = integer("installation")?.takeIf { it > 0 } ?: return response("invalid_request")
        val entrance = when (val value = arguments?.opt("entrance")) {
            null, JSONObject.NULL -> null
            is String -> value.ifEmpty { null }
            else -> return response("invalid_selection")
        }
        val configuration = integer("configuration") ?: return response("invalid_selection")
        val selection = HostedPortForwardingControl.Selection.create(configuration, entrance)
            ?: return response("invalid_selection")

        val (owner, transport) = tunChanges.withLock {
            val installed = active?.routes ?: return response("stale_owner")
            val current = installed.owner
            if (attachment <= 0 || attachment != current.generation || selectionGeneration != attachment ||
                physicalEpoch != attachment || modes.installationSequence != sequence ||
                modes.actual.rustTier != current.networkId || hostedPermissionRevoked.get() ||
                !verifiedRoute(installed) || !current.ownsInstalledReader(installed.offer)
            ) return response("stale_owner")
            val confirmed = current.currentPortPreferenceTransport() ?: return response("binding_unconfirmed")
            current to confirmed
        }
        // The SDK rechecks this exact reference while starting. Do not hold
        // the VPN lifecycle lock over settings CAS, fsync or SDK activation.
        return portStarts.withLock {
            val listener = integer("listenerGeneration")
            if (!owner.portBindings.matches(sequence, arguments?.optString("runtimeInstance"), listener) ||
                owner.currentPortPreferenceTransport() !== transport || modes.installationSequence != sequence ||
                hostedPermissionRevoked.get() || active?.routes?.owner !== owner
            ) return response("stale_owner")
            val address = owner.portEntrance(entrance) ?: return response("select_signed_address")
            val control = owner.forwardingControl
            val preferences = MeowzRustTierPortSettings.preferences
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                response(owner.portBindings.attempt(sequence, configuration, address,
                    preferences::load, control::readback) { next ->
                    control.enablePersistent(next, selection, preferences, revision, confirmedTransport = transport)
                })
            }
        }
    }

    override suspend fun runRustTierTrialCommand(
        attachment: Long, selectionGeneration: Long, physicalEpoch: Long, commandJson: String,
    ): String? {
        fun failure(code: String): String = JSONObject().put("ok", false).put("error", code).toString()
        if (commandJson.length > 128 * 1024 || commandJson.encodeToByteArray().size > 128 * 1024)
            return failure("invalid_request")
        if (BuildConfig.RUSTTIER_HOSTED) {
            val command = runCatching { JSONObject(commandJson) }.getOrNull() ?: return failure("invalid_request")
            val operation = command.optString("op")
            if (operation == "enableHostedPortPreference" || operation == "disableHostedPortPreference") {
                return hostedPortPreferenceCommand(
                    operation == "enableHostedPortPreference", attachment, selectionGeneration, physicalEpoch,
                    command.optJSONObject("args"),
                )
            }
            if (operation == "enableHostedPortForwarding" || operation == "disableHostedPortForwarding") {
                val args = command.optJSONObject("args") ?: return failure("invalid_request")
                val sequence = (args.opt("installation") as? Number)?.toLong()?.takeIf { it > 0 }
                    ?: return failure("invalid_request")
                val hosted = tunChanges.withLock {
                    val installed = active?.routes ?: return@withLock null
                    installed.owner.takeIf {
                        attachment > 0 && attachment == it.generation && selectionGeneration == attachment &&
                            physicalEpoch == attachment && modes.installationSequence == sequence &&
                            modes.actual.rustTier == it.networkId && it.ownsInstalledReader(installed.offer)
                    }?.also {
                        // Fence before leaving the current installation lock. A
                        // late stop must not reach this owner's replacement reader.
                        if (operation == "disableHostedPortForwarding") it.stopLocalPortForwarding()
                    }
                } ?: return failure("stale_owner")
                if (operation == "enableHostedPortForwarding") {
                    val selectedConfiguration = (args.opt("configuration") as? Number)?.toLong()
                        ?: return failure("invalid_selection")
                    val selection = HostedPortForwardingControl.Selection.create(
                        selectedConfiguration, args.optString("entrance").ifEmpty { null },
                    ) ?: return failure("invalid_selection")
                    val issue = portStarts.withLock {
                        val address = hosted.portEntrance(args.optString("entrance").ifEmpty { null })
                            ?: return failure("select_signed_address")
                        withContext(Dispatchers.IO) {
                            hosted.portBindings.attempt(sequence, selectedConfiguration, address,
                                MeowzRustTierPortSettings.preferences::load, hosted.forwardingControl::readback) { next ->
                                hosted.forwardingControl.start(next, selection)
                            }
                        }
                    }
                    if (issue != null) return failure(issue)
                }
                return JSONObject().put("ok", true).toString()
            }
            return hostedManagementCommand(attachment, selectionGeneration, physicalEpoch, command)
                ?: hostedUiCommand(attachment, selectionGeneration, physicalEpoch, commandJson)
        }
        val prepared = rustTierAttachmentOwner ?: return failure("missing_owner")
        val owner = data.engineInstance ?: return failure("missing_owner")
        fun stillCurrent(): Boolean {
            val path = rustTierColdGate(owner) ?: return false
            return attachment > 0 && ownedAttachment == attachment && data.engineInstance === owner &&
                rustTierAttachmentOwner === prepared && prepared.grant.generation == selectionGeneration &&
                prepared.path.physicalEpoch == physicalEpoch &&
                prepared.isCurrent(RustTierPrivateConsentStore.default.load(), path)
        }
        if (!stillCurrent()) return failure("stale_owner")
        val result = withContext(Dispatchers.IO) {
            owner.rustTierTrialCommand(attachment, selectionGeneration, physicalEpoch, commandJson)
        }
        if (!stillCurrent()) return failure("stale_owner")
        return result ?: failure("backend_error")
    }

    private suspend fun stopTunAttachment(): Boolean {
        val instance = data.engineInstance ?: return false
        val attachment = ownedAttachment
        rustTierAttachmentOwner = null
        val stopped = withContext(Dispatchers.IO) { instance.stopTun2Socks(attachment) }
        if (stopped) ownedAttachment = 0L
        return stopped
    }

    private fun publishForwarding() {
        val plan = tunPlan
        val proxy = if (plan != null && proxyForwarding && data.engineInstance != null)
            ForwardingControl.PROXY else 0
        val overlay = if (!overlayApplyUnknown && plan?.overlayEnabled == true) ForwardingControl.OVERLAY else 0
        data.setForwarding(proxy or overlay)
        data.setTunAddresses(plan?.envelope?.let { envelope ->
            VpnTunAddresses(
                envelope.addresses.ipv4Cidr,
                envelope.addresses.ipv6Cidr.takeIf { envelope.ipv6 },
            )
        })
    }

    private suspend fun startVpn() {
        proxyForwarding = true
        overlayApplyUnknown = false
        val plan = buildPlan()
        val fd = try {
            establish(plan)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            tunFailure(io.github.bryanheby.meowz.android.core.R.string.tun_start_android)
        }
        conn = fd
        try {
            attachTun(fd, plan)
        } catch (e: Exception) {
            if (plan.rustTierPrivate != null &&
                e !is MeowzAndroidInstance.TunRetirementPending &&
                e !is kotlinx.coroutines.CancellationException) {
                // Native acknowledged failure. Close the same original TUN;
                // neither a legacy nor a proxy-only fallback is attempted.
                closeTun(fd)
                conn = null
            }
            if (e is MeowzAndroidInstance.TunRetirementPending ||
                e is kotlinx.coroutines.CancellationException) throw e
            tunFailure(if (BuildConfig.RUSTTIER_HOSTED && plan.rustTierPrivate != null) {
                io.github.bryanheby.meowz.android.core.R.string.tun_start_rusttier
            } else {
                io.github.bryanheby.meowz.android.core.R.string.tun_start_native
            })
        }
        tunPlan = plan
        publishForwarding()
        rememberAppliedSubscription()
        // Records in the logbook which network the VPN sits on, and what the
        // apps on it are told, as the networks change.
        networkChanges?.stop()
        val networkChanges = NetworkChangeRecorder(this).also { it.start() }
        this.networkChanges = networkChanges
        // The underlying network. From API 29 a VPN that declares none sits on
        // the default network and follows it, its capabilities included; one
        // it declares is what Android answers the apps on it with
        // (getActiveNetworkInfo), even once that network is gone. A VPN that
        // declared the Wi-Fi it then left had the apps believe they were
        // offline until it restarted. Below API 29 nothing is followed, so
        // the declaration follows the default network instead, as
        // Clash Meta for Android does.
        underlying?.stop()
        underlying = if (shouldDeclareUnderlyingNetwork(Build.VERSION.SDK_INT)) {
            DefaultNetwork(this) { network, _ ->
                setUnderlyingNetworks(network?.let { arrayOf(it) })
                networkChanges.declare(network)
                Timber.d("VpnService: setUnderlyingNetworks=$network")
            }.also { it.start() }
        } else {
            null
        }
    }

    override suspend fun applyZeroTier(): Int = tunChanges.withLock {
        if (BuildConfig.RUSTTIER_HOSTED || !BuildConfig.ZEROTIER) return@withLock ForwardingControl.OFFLINE
        if (data.state != io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) {
            return@withLock if (data.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Stopped)
                ForwardingControl.OFFLINE else ForwardingControl.FAILED
        }
        if (data.engineInstance?.ownsTunAttachment(ownedAttachment) != true)
            return@withLock ForwardingControl.INDETERMINATE
        try {
            val proposed = buildPlan(reconfiguring = true)
            if (!proposed.overlayEnabled && (!proxyForwarding || data.engineInstance?.profile?.id == 0L)) {
                // There is no remaining tunnel to keep available.
                stopRunner()
                return@withLock ForwardingControl.STOPPED
            }
            val old = tunPlan
            if (!overlayApplyUnknown && proposed == old) return@withLock ForwardingControl.APPLIED
            val replaceInterface = old == null || old.envelope.requiresNewInterface(proposed.envelope)
            if (!replaceInterface && !overlayApplyUnknown) {
                when (withContext(Dispatchers.IO) {
                    OverlayPlatform.apply(proposed.nativeConfig(proxyForwarding))
                }) {
                    0 -> {
                        tunPlan = proposed
                        publishForwarding()
                        return@withLock ForwardingControl.APPLIED
                    }
                    1 -> Unit // same interface, native forwarding only needs rebuilding
                    -2 -> {
                        // Native began a transition but has not acknowledged it.
                        // The meowz engine stays active; don't guess the ZT state.
                        overlayApplyUnknown = true
                        publishForwarding()
                        return@withLock ForwardingControl.INDETERMINATE
                    }
                    else -> return@withLock ForwardingControl.FAILED
                }
            }
            replaceForwarding(old, proposed, replaceInterface)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "applying ZeroTier settings failed")
            ForwardingControl.FAILED
        }
    }

    /** Rebind a data-plane only; never recreate MeowzAndroidInstance or its controller.
     * A scoped native stop must acknowledge before any Android interface change.
     * If Android rejects establishment, reopen the still-owned incumbent FD.
     */
    private fun recoverStockTun(attachment: Long, plan: TunPlan) {
        if (stockTunRecovery?.handlesFailure(attachment) == true) return
        val engine = data.engineInstance ?: run {
            stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.vpn_proxy_reader_stopped))
            return
        }
        val recovery = StockTunRecovery(attachment, stockTunRecoveryBudget)
        stockTunRecovery = recovery
        data.setForwarding(0)
        FaultDiagnostics.record(FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Started.code)
        data.binder.launch(Dispatchers.Main) {
            fun isCurrent(): Boolean =
                stockTunRecovery === recovery && data.engineInstance === engine &&
                    data.state in listOf(
                        io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting,
                        io.github.bryanheby.meowz.android.vpn.ServiceState.Connected,
                    ) &&
                    prepare(this@VpnService) == null
            val outcome = recovery.run(isCurrent = ::isCurrent) {
                tunChanges.withLock { rebuildStockTun(engine, plan, ::isCurrent) }
            }
            tunChanges.withLock {
                if (stockTunRecovery !== recovery) return@withLock
                stockTunRecovery = null
                when (outcome) {
                    StockTunRecoveryOutcome.Restored -> Unit
                    StockTunRecoveryOutcome.RetirementUnconfirmed -> {
                        FaultDiagnostics.record(
                            FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED,
                            TunTransitionFailure.RetirementUnconfirmed.code,
                        )
                        stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.notification_stop_unconfirmed))
                    }
                    StockTunRecoveryOutcome.Exhausted -> {
                        if (ownedAttachment > 0L) {
                            FaultDiagnostics.record(
                                FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED,
                                TunTransitionFailure.RetirementUnconfirmed.code,
                            )
                            stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.notification_stop_unconfirmed))
                        } else {
                            FaultDiagnostics.record(
                                FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY,
                                ProxyQueueRecoveryEvent.Exhausted.code,
                            )
                            stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.vpn_proxy_reader_stopped))
                        }
                    }
                    StockTunRecoveryOutcome.Aborted -> {
                        if (prepare(this@VpnService) != null && data.state in listOf(
                                io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting,
                                io.github.bryanheby.meowz.android.vpn.ServiceState.Connected,
                            )
                        ) {
                            stopRunner(msg = getString(io.github.bryanheby.meowz.android.core.R.string.vpn_permission_revoked))
                        }
                    }
                }
            }
        }
    }

    private suspend fun rebuildStockTun(
        engine: MeowzAndroidInstance,
        plan: TunPlan,
        isCurrent: () -> Boolean,
    ): StockTunRecoveryStep = withContext(kotlinx.coroutines.NonCancellable) {
        var descriptor = conn
        var attachment = ownedAttachment
        rebuildStockTunStep(
            isCurrent = isCurrent,
            retire = {
                // Even if data.engineInstance was replaced during JNI, only the
                // captured engine can acknowledge retirement of this attachment.
                val stopped = attachment <= 0 || withContext(Dispatchers.IO) {
                    engine.stopTun2Socks(attachment)
                }
                if (stopped) {
                    closeTun(descriptor)
                    if (conn === descriptor && ownedAttachment == attachment) {
                        ownedAttachment = 0L
                        rustTierAttachmentOwner = null
                        conn = null
                        tunPlan = null
                    }
                    descriptor = null
                    attachment = 0L
                }
                stopped
            },
            attach = {
                val fd = establish(plan)
                descriptor = fd
                conn = fd
                try {
                    attachTun(fd, plan)
                } finally {
                    attachment = ownedAttachment
                }
            },
            ownsReader = {
                descriptor === conn && descriptor?.fileDescriptor?.valid() == true &&
                    attachment > 0L && attachment == ownedAttachment && engine.ownsTunAttachment(attachment)
            },
            publish = {
                tunPlan = plan
                publishForwarding()
                FaultDiagnostics.record(FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Restored.code)
            },
        )
    }

    private suspend fun replaceForwarding(old: TunPlan?, proposed: TunPlan, replaceInterface: Boolean): Int {
        stockTunRecovery = null
        val previousFd = conn
        if (!stopTunAttachment()) {
            tunPlan = null
            publishForwarding()
            return ForwardingControl.INDETERMINATE
        }
        tunPlan = null
        val nextFd = try {
            if (replaceInterface || previousFd == null) establish(proposed) else previousFd
        } catch (e: Exception) {
            Timber.w(e, "VPN interface replacement rejected")
            return restoreForwarding(old, previousFd, establishPrevious = false)
        }
        conn = nextFd
        if (previousFd !== nextFd) closeTun(previousFd)
        try {
            attachTun(nextFd, proposed)
            tunPlan = proposed
            overlayApplyUnknown = false
            publishForwarding()
            return ForwardingControl.REBUILT
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: MeowzAndroidInstance.TunRetirementPending) {
            Timber.w(e, "new VPN forwarding failed; waiting for retirement before rollback")
            val retired = stopTunAttachment()
            if (!retired) {
                // Keep the existing Android interface fail closed. Never install an
                // old net plan or release the attachment while native still owns it.
                publishForwarding()
                return ForwardingControl.INDETERMINATE
            }
        } catch (e: Exception) {
            Timber.w(e, "new VPN forwarding failed; restoring previous plan")
        }
        return restoreForwarding(old, nextFd, establishPrevious = replaceInterface)
    }

    // Invoked only after the failed or previous worker was acknowledged.
    private suspend fun restoreForwarding(old: TunPlan?, currentFd: ParcelFileDescriptor?, establishPrevious: Boolean): Int {
        if (old != null && currentFd != null && !overlayApplyUnknown) {
            try {
                val recovery = if (establishPrevious) establish(old) else currentFd
                conn = recovery
                if (recovery !== currentFd) closeTun(currentFd)
                attachTun(recovery, old)
                tunPlan = old
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: MeowzAndroidInstance.TunRetirementPending) {
                Timber.w(e, "rollback VPN worker retirement is still pending")
                publishForwarding()
                return ForwardingControl.INDETERMINATE
            } catch (e: Exception) {
                Timber.w(e, "previous forwarding could not be restored")
            }
        }
        publishForwarding()
        return ForwardingControl.FAILED
    }

    private fun hostedReaders(): HostedModeCoordinator.Mode =
        active?.takeIf { it.fd === conn && it.fd.fileDescriptor.valid() && hasInstalledReader(it) }?.mode
            ?: HostedModeCoordinator.Mode()

    override suspend fun setProxyForwarding(enabled: Boolean): Int {
        if (data.state != io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) return ForwardingControl.OFFLINE
        if (BuildConfig.RUSTTIER_HOSTED) {
            // Register intent before waiting for another request's preflight.
            val request = modes.requestProxy(enabled)
            return tunChanges.withLock {
                val failure = reconcileModes(request)
                when (modes.outcome(request, hostedReaders(), !hostedPermissionRevoked.get() && prepare(this) == null)) {
                    HostedModeCoordinator.Outcome.Applied -> if (failure == null) ForwardingControl.APPLIED else ForwardingControl.FAILED
                    HostedModeCoordinator.Outcome.Waiting -> ForwardingControl.INDETERMINATE
                    HostedModeCoordinator.Outcome.Revoked -> ForwardingControl.OFFLINE
                    HostedModeCoordinator.Outcome.Superseded, HostedModeCoordinator.Outcome.Failed -> ForwardingControl.FAILED
                }
            }
        }
        if (!BuildConfig.ZEROTIER) return ForwardingControl.OFFLINE
        val request = ++stockForwardingRequest
        return tunChanges.withLock {
            val plan = tunPlan
            val engine = data.engineInstance ?: return@withLock ForwardingControl.OFFLINE
            val attachment = ownedAttachment
            if (overlayApplyUnknown || plan?.overlayEnabled != true || engine.profile.id == 0L) return@withLock ForwardingControl.OFFLINE
            fun current() = request == stockForwardingRequest && data.engineInstance === engine &&
                data.state == io.github.bryanheby.meowz.android.vpn.ServiceState.Connected && prepare(this) == null &&
                tunPlan === plan && attachment == ownedAttachment && engine.ownsTunAttachment(attachment)
            if (!current()) return@withLock ForwardingControl.INDETERMINATE
            if (proxyForwarding != enabled) {
                if (withContext(Dispatchers.IO) { OverlayPlatform.setProxyForwarding(enabled) } != 0) {
                    return@withLock ForwardingControl.FAILED
                }
                // Record the native result for a queued opposite command, but
                // do not publish or acknowledge a superseded request.
                if (data.engineInstance === engine && attachment == ownedAttachment) proxyForwarding = enabled
                if (!current()) return@withLock ForwardingControl.INDETERMINATE
            }
            publishForwarding()
            ForwardingControl.APPLIED
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        data.binder.close()
    }
}
