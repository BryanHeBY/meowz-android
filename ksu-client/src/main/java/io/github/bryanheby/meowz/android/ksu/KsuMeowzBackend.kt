package io.github.bryanheby.meowz.android.ksu

import android.app.Activity
import android.app.Application
import android.content.Context
import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.aidl.SessionStats
import io.github.bryanheby.meowz.android.aidl.TrafficStats
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.RouteMode
import io.github.bryanheby.meowz.android.bg.HostedAppCaptureIssue
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuDaemonControl
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuLanMode
import io.github.bryanheby.meowz.android.contract.KsuLanPolicy
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.contract.KsuStartupPhase
import io.github.bryanheby.meowz.android.contract.MeowzBackend
import io.github.bryanheby.meowz.android.contract.MeowzConfigValidator
import io.github.bryanheby.meowz.android.contract.MeowzFaultDiagnosticsStore
import io.github.bryanheby.meowz.android.contract.MeowzIpGeoStore
import io.github.bryanheby.meowz.android.contract.MeowzLogbookStore
import io.github.bryanheby.meowz.android.contract.MeowzOverrideStore
import io.github.bryanheby.meowz.android.contract.MeowzPerAppStore
import io.github.bryanheby.meowz.android.contract.MeowzProfileStore
import io.github.bryanheby.meowz.android.contract.MeowzReloadEvents
import io.github.bryanheby.meowz.android.contract.MeowzRouteModeStore
import io.github.bryanheby.meowz.android.contract.MeowzRuntimeController
import io.github.bryanheby.meowz.android.contract.MeowzTrafficHistoryStore
import io.github.bryanheby.meowz.android.contract.MeowzTrafficLedgerStore
import io.github.bryanheby.meowz.android.contract.MeowzTunAddressStore
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.contract.TrafficPeriods
import io.github.bryanheby.meowz.android.contract.StartOnBootController
import io.github.bryanheby.meowz.android.diagnostics.FaultEvent
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.logbook.LogbookLevel
import io.github.bryanheby.meowz.android.logbook.LogbookPage
import io.github.bryanheby.meowz.android.net.IpGeo
import io.github.bryanheby.meowz.android.net.ProxyProbeTransport
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.DnsIssue
import io.github.bryanheby.meowz.android.preference.DnsPreference
import io.github.bryanheby.meowz.android.preference.DnsSettings
import io.github.bryanheby.meowz.android.preference.DnsWireOverride
import io.github.bryanheby.meowz.android.preference.ExitIpPreference
import io.github.bryanheby.meowz.android.preference.OverrideSection
import io.github.bryanheby.meowz.android.preference.ProfileOverrideValues
import io.github.bryanheby.meowz.android.preference.SavedDnsPreference
import io.github.bryanheby.meowz.android.preference.ThemeModePreference
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppMode
import io.github.bryanheby.meowz.android.repo.SubscriptionRefresh
import io.github.bryanheby.meowz.android.repo.TrafficTotals
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * Unprivileged KernelSU backend talking to `ksu-daemon` over a single
 * peer-authenticated Unix domain socket. All durable business state lives in
 * `/data/local/meowz/`; every mutation updates flows strictly from daemon readback.
 */
class KsuMeowzBackend(
    private val scope: CoroutineScope,
    initialSocketPath: String,
    private val readTheme: () -> io.github.bryanheby.meowz.android.preference.ThemeMode,
    private val writeTheme: (io.github.bryanheby.meowz.android.preference.ThemeMode) -> Unit,
    private val readExitIp: () -> Boolean,
    private val writeExitIp: (Boolean) -> Unit,
    private val saveSocketPath: (String) -> Unit,
    private val clearSocketPath: () -> Unit,
    private val baseUrl: HttpUrl = KsuDaemonClient.DEFAULT_BASE_URL,
    private val clientFactory: (String) -> OkHttpClient = ::createKsuOkHttpClient,
    private val onAppStart: () -> Unit = {},
    private val transitionPollIntervalMs: Long = DEFAULT_TRANSITION_POLL_INTERVAL_MS,
    private val initialPollDelayMs: Long = DEFAULT_INITIAL_POLL_DELAY_MS,
) : MeowzBackend, MeowzRuntimeController, KsuDaemonControl {

    constructor(context: Context, scope: CoroutineScope) : this(
        scope = scope,
        initialSocketPath = KsuLocalPrefs(context).socketPath,
        readTheme = { KsuLocalPrefs(context).themeMode },
        writeTheme = { KsuLocalPrefs(context).themeMode = it },
        readExitIp = { KsuLocalPrefs(context).showExitIp },
        writeExitIp = { KsuLocalPrefs(context).showExitIp = it },
        saveSocketPath = { KsuLocalPrefs(context).socketPath = it },
        clearSocketPath = { KsuLocalPrefs(context).resetSocketPath() },
    )

    override val isKsu: Boolean = true
    override val supportsVpnNotifications: Boolean = false
    override val runtime: MeowzRuntimeController = this
    override val ksuControl: KsuDaemonControl = this

    @Volatile private var currentSocketPath: String = initialSocketPath
    @Volatile private var cachedClient: Pair<String, OkHttpClient>? = null
    private val clientLock = Any()
    private val stateLock = Any()
    private val bindingCounter = AtomicLong(1L)
    private val readbackEpoch = AtomicLong(0L)
    private val inFlightTransitions = AtomicInteger(0)
    private val reconcilePollsRemaining = AtomicInteger(0)
    private val refreshMutex = Mutex()

    // Only the latest settings check owns the transient Connecting label.
    // Overlapping checks inherit the last stable status, never another spinner.
    private class ConnectionTest(val previous: KsuConnectionStatus)
    private var activeTest: ConnectionTest? = null

    @Volatile private var bound = false
    private var trafficJob: Job? = null
    private var trafficConn: Pair<Long, String>? = null
    private var trafficRunId: String? = null
    private var transitionPollJob: Job? = null
    private var transitionPollConn: Pair<Long, String>? = null
    private data class Transition(
        val binding: Pair<Long, String>,
        val start: Boolean,
        val result: Deferred<String?>,
    )
    private var lastTransition: Transition? = null
    private val _pendingStart = MutableStateFlow<Boolean?>(null)
    override val pendingStart: StateFlow<Boolean?> = _pendingStart.asStateFlow()

    private val client = KsuDaemonClient(
        baseUrl = baseUrl,
        clientProvider = ::currentOkHttpClient,
    )

    private fun currentOkHttpClient(): OkHttpClient = synchronized(clientLock) {
        val path = currentSocketPath
        val existing = cachedClient
        if (existing != null && existing.first == path) return existing.second
        val created = clientFactory(path)
        cachedClient = path to created
        created
    }

    private val apiFactory = MeowzAndroidApi.SessionFactory(
        unixClientForPath = { path ->
            synchronized(clientLock) {
                val existing = cachedClient
                if (existing != null && existing.first == path) existing.second
                else clientFactory(path).also {
                    if (path == currentSocketPath) cachedClient = path to it
                }
            }
        },
    )

    // -------------------------------------------------------------------------
    // Flows (strict daemon readback; no optimistic fake state)
    // -------------------------------------------------------------------------

    private val _snapshot = MutableStateFlow(KsuDaemonSnapshot(socketPath = initialSocketPath))
    override val snapshot: StateFlow<KsuDaemonSnapshot> = _snapshot.asStateFlow()

    private val _lifecycle = MutableStateFlow(VpnLifecycle(unixSocketPath = initialSocketPath))
    override val lifecycle: StateFlow<VpnLifecycle> = _lifecycle.asStateFlow()

    private val _state = MutableStateFlow(ServiceState.Idle)
    override val state: StateFlow<ServiceState> = _state.asStateFlow()

    private val _traffic = MutableStateFlow(TrafficStats())
    override val traffic: StateFlow<TrafficStats> = _traffic.asStateFlow()

    private val _profileName = MutableStateFlow("")
    override val profileName: StateFlow<String> = _profileName.asStateFlow()

    private val _serviceIssue = MutableStateFlow<String?>(null)
    override val serviceIssue: StateFlow<String?> = _serviceIssue.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _dnsIssues = MutableSharedFlow<DnsIssue>(extraBufferCapacity = 4)
    override val dnsIssues: SharedFlow<DnsIssue> = _dnsIssues.asSharedFlow()

    private val _hostedMode = MutableStateFlow<HostedVpnModeState?>(null)
    override val hostedMode: StateFlow<HostedVpnModeState?> = _hostedMode.asStateFlow()

    private val _proxyForwarding = MutableStateFlow(true)
    override val proxyForwarding: StateFlow<Boolean> = _proxyForwarding.asStateFlow()

    private val _overlayForwarding = MutableStateFlow(false)
    override val overlayForwarding: StateFlow<Boolean> = _overlayForwarding.asStateFlow()

    private val _startOnBootEnabled = MutableStateFlow(false)
    private val _profilesFlow = MutableStateFlow<List<ProfileRecord>>(emptyList())
    private val _reloads = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val _rejected = MutableSharedFlow<String>(extraBufferCapacity = 1)

    @Volatile private var lastStatus: KsuStatusResponse? = null
    @Volatile private var loadedPerApp: Pair<Long, KsuPerAppDto>? = null

    private fun currentConnection(): Pair<Long, String> = synchronized(clientLock) {
        bindingCounter.get() to currentSocketPath
    }

    private fun isCurrentConnection(conn: Pair<Long, String>): Boolean = synchronized(clientLock) {
        bindingCounter.get() == conn.first && currentSocketPath == conn.second
    }

    override val themeMode: ThemeModePreference by lazy {
        ThemeModePreference(read = readTheme, write = writeTheme)
    }

    override val showExitIp: ExitIpPreference by lazy {
        ExitIpPreference(scope = scope, read = readExitIp, write = writeExitIp)
    }

    override val apiForSession: (ControllerSession) -> MeowzAndroidApi = apiFactory::forSession

    override val probeTransport: ProxyProbeTransport = object : ProxyProbeTransport {
        override fun probe(id: Long, proxy: String, kind: String, arg: String): String =
            client.runProbeBlocking(id, proxy, kind, arg)

        override fun cancel(id: Long) = client.cancelProbeBlocking(id)
    }

    // -------------------------------------------------------------------------
    // Lifecycle & daemon readback
    // -------------------------------------------------------------------------

    override fun bind(context: Context) {
        bound = true
        refresh()
    }

    override fun unbind(context: Context) {
        bound = false
        synchronized(stateLock) {
            reconcilePollsRemaining.set(0)
            stopTrafficStreamLocked()
            stopTransitionPollingLocked()
        }
    }

    override fun refresh() {
        scope.launch {
            refreshStatusInternal()
            runCatching { refreshProfilesInternal() }
        }
    }

    private suspend fun refreshStatusInternal(
        conn: Pair<Long, String> = currentConnection(),
        suppressTransientTimeoutDisconnect: Boolean = false,
        onlyWhileTransitional: Boolean = false,
        test: ConnectionTest? = null,
    ): Result<KsuDaemonSnapshot> = refreshMutex.withLock {
        if (!isCurrentConnection(conn)) return@withLock Result.failure(IOException("stale_connection"))
        if (test != null && synchronized(stateLock) { activeTest !== test }) {
            return@withLock Result.failure(IOException("stale_connection"))
        }
        if (onlyWhileTransitional &&
            inFlightTransitions.get() == 0 &&
            reconcilePollsRemaining.get() == 0 &&
            _lifecycle.value.state != ServiceState.Connecting &&
            _lifecycle.value.state != ServiceState.Stopping
        ) {
            return@withLock Result.success(_snapshot.value)
        }
        val pollStartEpoch = readbackEpoch.get()
        try {
            val status = client.status()
            val snap = applyPolledStatus(status, conn, pollStartEpoch, test)
                ?: return@withLock Result.failure(IOException("stale_connection"))
            Result.success(snap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isCurrentConnection(conn)) {
                return@withLock Result.failure(IOException("stale_connection"))
            }
            if (suppressTransientTimeoutDisconnect && isTimeoutFailure(e)) {
                return@withLock Result.failure(e)
            }
            synchronized(stateLock) {
                if (!ownsReadbackLocked(conn, test)) {
                    return@withLock Result.failure(IOException("stale_connection"))
                }
                if (readbackEpoch.get() != pollStartEpoch) {
                    return@withLock Result.success(_snapshot.value)
                }
                applyConnectionFailureLocked(e, conn)
            }
            Result.failure(e)
        }
    }

    private fun applyConnectionFailureLocked(error: Exception, conn: Pair<Long, String>) {
        // A ping can fail while a status poll is still in flight. Fence that
        // poll before retiring the run and its traffic stream.
        readbackEpoch.incrementAndGet()
        activeTest = null
        lastStatus = null
        _snapshot.value = _snapshot.value.copy(
            connectionStatus = classifyKsuFailure(error, conn.second),
            socketPath = conn.second,
            pid = null,
            actualMode = null,
            actualFirewallV4 = null,
            actualFirewallV6 = null,
            systemProxyApplied = false,
            startupPhase = KsuStartupPhase.NONE,
            retryAttempt = 0,
            retryInSeconds = 0,
            lan = null,
            lastError = null,
            lastErrorCode = null,
        )
        _serviceIssue.value = null
        _lifecycle.value = VpnLifecycle(
            state = ServiceState.Idle,
            binding = conn.first,
            unixSocketPath = conn.second,
        )
        _state.value = ServiceState.Idle
        stopTrafficStreamLocked()
        _profileName.value = ""
        _traffic.value = TrafficStats()
    }

    private fun applyAuthoritativeStatus(
        status: KsuStatusResponse,
        conn: Pair<Long, String> = currentConnection(),
    ): KsuDaemonSnapshot? = synchronized(stateLock) {
        if (!isCurrentConnection(conn)) return@synchronized null
        readbackEpoch.incrementAndGet()
        applyStatusReadbackLocked(status, conn)
    }

    // A passive poll has a null owner. Neither its success nor its failure
    // may settle a settings check while that check is waiting for ping.
    // Authoritative replies to start/stop commands still take precedence.
    private fun ownsReadbackLocked(conn: Pair<Long, String>, test: ConnectionTest?): Boolean =
        isCurrentConnection(conn) && activeTest === test

    private fun applyPolledStatus(
        status: KsuStatusResponse,
        conn: Pair<Long, String>,
        pollStartEpoch: Long,
        test: ConnectionTest?,
    ): KsuDaemonSnapshot? = synchronized(stateLock) {
        if (!ownsReadbackLocked(conn, test)) return@synchronized null
        if (readbackEpoch.get() != pollStartEpoch) {
            // An authoritative mutation/transition response arrived while this
            // poll was in flight; ignore the stale snapshot.
            return@synchronized _snapshot.value
        }
        applyStatusReadbackLocked(status, conn)
    }

    private fun applyStatusReadbackLocked(
        status: KsuStatusResponse,
        conn: Pair<Long, String>,
    ): KsuDaemonSnapshot {
        activeTest = null
        reconcilePollsRemaining.set(0)
        val prevState = _lifecycle.value.state
        val prevRunId = _lifecycle.value.runId
        lastStatus = status
        val snap = status.toDaemonSnapshot(conn.second, conn.first)
        val nextLifecycle = status.toVpnLifecycle(conn.first, conn.second)
        _snapshot.value = snap
        _lifecycle.value = nextLifecycle
        _state.value = nextLifecycle.state
        _profileName.value = nextLifecycle.profileName
        _traffic.value = status.traffic.toModel()
        _startOnBootEnabled.value = status.settings.startOnBoot
        _serviceIssue.value = status.applyError ?: snap.lastError
        if (prevState == ServiceState.Connected &&
            nextLifecycle.state == ServiceState.Connected &&
            prevRunId != null &&
            nextLifecycle.runId != null &&
            prevRunId != nextLifecycle.runId
        ) {
            _reloads.tryEmit(Unit)
        }
        if (bound && nextLifecycle.state == ServiceState.Connected) {
            ensureTrafficStreamLocked(conn, nextLifecycle.runId)
        } else {
            stopTrafficStreamLocked()
        }
        if (nextLifecycle.state == ServiceState.Connecting || nextLifecycle.state == ServiceState.Stopping) {
            ensureTransitionPollingLocked(conn, immediate = false)
        }
        return snap
    }

    private fun beginTransition(conn: Pair<Long, String>) {
        synchronized(stateLock) {
            inFlightTransitions.incrementAndGet()
            if (isCurrentConnection(conn)) {
                ensureTransitionPollingLocked(conn, immediate = true)
            }
        }
    }

    private fun endTransition(conn: Pair<Long, String>, keepPolling: Boolean = false) {
        synchronized(stateLock) {
            val remaining = inFlightTransitions.decrementAndGet().coerceAtLeast(0)
            if (remaining == 0) {
                val st = _lifecycle.value.state
                val isTransitional =
                    st == ServiceState.Connecting || st == ServiceState.Stopping
                if (isCurrentConnection(conn) && (keepPolling || isTransitional)) {
                    if (keepPolling && !isTransitional) {
                        reconcilePollsRemaining.set(MAX_TIMEOUT_RECONCILE_POLLS)
                    }
                    ensureTransitionPollingLocked(conn, immediate = false)
                } else {
                    reconcilePollsRemaining.set(0)
                    stopTransitionPollingLocked()
                }
            }
        }
    }

    private fun ensureTransitionPollingLocked(conn: Pair<Long, String>, immediate: Boolean) {
        if (transitionPollJob?.isActive == true && transitionPollConn == conn) return
        stopTransitionPollingLocked()
        transitionPollConn = conn
        transitionPollJob = scope.launch(Dispatchers.IO) {
            val owner = coroutineContext[Job]
            delay(if (immediate) initialPollDelayMs else transitionPollIntervalMs)
            while (isCurrentConnection(conn)) {
                val suppressTimeoutDisconnect = synchronized(stateLock) {
                    inFlightTransitions.get() > 0 || reconcilePollsRemaining.get() > 0
                }
                val res = refreshStatusInternal(
                    conn = conn,
                    suppressTransientTimeoutDisconnect = suppressTimeoutDisconnect,
                    onlyWhileTransitional = true,
                )
                val keepPolling = synchronized(stateLock) {
                    if (transitionPollJob !== owner) return@synchronized false
                    val activeTransitions = inFlightTransitions.get() > 0
                    val currentState = _lifecycle.value.state
                    val isTransitional =
                        currentState == ServiceState.Connecting || currentState == ServiceState.Stopping
                    if (!activeTransitions && !isTransitional) {
                        reconcilePollsRemaining.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                    val offline = !activeTransitions && res.isFailure &&
                        _snapshot.value.connectionStatus.isHardOfflineFailure()
                    if (offline) reconcilePollsRemaining.set(0)
                    val keep = !offline && (activeTransitions || isTransitional || reconcilePollsRemaining.get() > 0)
                    if (!keep) {
                        // Retire the poller in the same critical section as the decision.
                        // A finishing command can now always install its reconciliation poller.
                        transitionPollJob = null
                        transitionPollConn = null
                    }
                    keep
                }
                if (!keepPolling) break
                delay(transitionPollIntervalMs)
            }
            synchronized(stateLock) {
                if (transitionPollJob === owner) {
                    transitionPollJob = null
                    transitionPollConn = null
                }
            }
        }
    }

    private fun stopTransitionPollingLocked() {
        transitionPollJob?.cancel()
        transitionPollJob = null
        transitionPollConn = null
    }

    private fun ensureTrafficStreamLocked(conn: Pair<Long, String>, runId: String?) {
        if (trafficJob?.isActive == true && trafficConn == conn && trafficRunId == runId) return
        stopTrafficStreamLocked()
        trafficConn = conn
        trafficRunId = runId
        trafficJob = scope.launch(Dispatchers.IO) {
            val owner = coroutineContext[Job]
            while (bound &&
                isCurrentConnection(conn) &&
                _lifecycle.value.state == ServiceState.Connected &&
                _lifecycle.value.runId == runId
            ) {
                try {
                    client.observeTrafficWebSocket().collect { sample ->
                        synchronized(stateLock) {
                            // A replacement stream may reuse both the path and run ID.
                            if (trafficJob === owner && isCurrentConnection(conn) && _lifecycle.value.runId == runId) {
                                _traffic.value = sample
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.d(e, "KSU traffic WS disconnected")
                }
                if (!bound || !isCurrentConnection(conn)) break
                refreshStatusInternal(
                    conn = conn,
                    suppressTransientTimeoutDisconnect = inFlightTransitions.get() > 0,
                )
                if (bound &&
                    isCurrentConnection(conn) &&
                    _lifecycle.value.state == ServiceState.Connected &&
                    _lifecycle.value.runId == runId
                ) {
                    delay(1_500L)
                }
            }
            synchronized(stateLock) {
                if (trafficJob === owner) {
                    trafficJob = null
                    trafficConn = null
                    trafficRunId = null
                }
            }
        }
    }

    private fun stopTrafficStreamLocked() {
        trafficJob?.cancel()
        trafficJob = null
        trafficConn = null
        trafficRunId = null
    }

    private suspend fun reconcileAfterTransitionError(
        conn: Pair<Long, String>,
        error: Exception,
        targetState: ServiceState,
    ): Pair<String?, Boolean> {
        val fallback = error.message ?: error::class.java.simpleName
        if (!isCurrentConnection(conn)) return fallback to false
        val readback = refreshStatusInternal(
            conn = conn,
            suppressTransientTimeoutDisconnect = true,
        )
        return readback.fold(
            onSuccess = {
                val actualState = _lifecycle.value.state
                when {
                    actualState == targetState -> lastStatus?.runtime?.legacyError() to false
                    actualState == ServiceState.Connecting || actualState == ServiceState.Stopping ->
                        null to true
                    else -> (lastStatus?.runtime?.legacyError() ?: fallback) to false
                }
            },
            onFailure = { pollError ->
                fallback to isTimeoutFailure(pollError)
            },
        )
    }

    override suspend fun connect(context: Context): String? = transition(start = true)

    override suspend fun disconnect(context: Context): String? = transition(start = false)

    // Only adjacent equal intents may share a result. Queue opposing intents in caller
    // order, independently of the lifetime of the screen which submitted them.
    private suspend fun transition(start: Boolean): String? {
        val conn = currentConnection()
        val deferred = synchronized(stateLock) {
            val previous = lastTransition?.takeIf { it.binding == conn && it.result.isActive }
            if (previous != null && previous.start == start) {
                previous.result
            } else {
                val task = scope.async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    previous?.result?.join()
                    if (!isCurrentConnection(conn)) return@async "stale_connection"
                    beginTransition(conn)
                    var keepPolling = false
                    try {
                        val status = if (start) client.startRuntime() else client.stopRuntime()
                        if (applyAuthoritativeStatus(status, conn) == null) return@async "stale_connection"
                        status.runtime.commandError()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: KsuHttpException) {
                        // A rejected command remains rejected. Prefer only a matching error from a
                        // new status on this binding, never an old cached failure or raw HTTP body.
                        val readback = refreshStatusInternal(conn).getOrNull()
                        if (!isCurrentConnection(conn)) return@async "stale_connection"
                        readback?.takeIf { it.lastErrorCode == (e.errorCode ?: e.errorKind) }
                            ?.lastError?.takeIf { it.isNotBlank() }
                            ?: e.message ?: e::class.java.simpleName
                    } catch (e: Exception) {
                        val target = if (start) ServiceState.Connected else ServiceState.Stopped
                        val (err, shouldKeepPolling) = reconcileAfterTransitionError(conn, e, target)
                        keepPolling = shouldKeepPolling
                        err
                    } finally {
                        endTransition(conn, keepPolling)
                    }
                }
                lastTransition = Transition(conn, start, task)
                _pendingStart.value = start
                task.invokeOnCompletion {
                    synchronized(stateLock) {
                        if (lastTransition?.result === task) {
                            lastTransition = null
                            _pendingStart.value = null
                        }
                    }
                }
                task.start()
                task
            }
        }
        return deferred.await()
    }

    override suspend fun setProxyForwarding(enabled: Boolean): Int = 0

    override suspend fun sessionStats(): SessionStats? {
        val conn = currentConnection()
        val epoch = readbackEpoch.get()
        return try {
            val status = client.status()
            status.sessionStats?.toModel()?.takeIf {
                isCurrentConnection(conn) && epoch == readbackEpoch.get() &&
                    status.runtime.runId == _lifecycle.value.runId
            }
        } catch (_: IOException) {
            null
        }
    }

    override suspend fun applyDnsSettings(settings: String, selectedId: Long): String? = try {
        client.applyDns(settings, selectedId, _lifecycle.value.runId.orEmpty())
    } catch (e: KsuHttpException) {
        Timber.w(e, "KSU applyDns rejected")
        DnsIssue.SAVE_FAILED.name
    } catch (e: IOException) {
        Timber.w(e, "KSU applyDns failed")
        DnsIssue.SERVICE_UNAVAILABLE.name
    }

    override suspend fun dnsStatus(): String? = runCatching { client.dnsStatus() }.getOrNull()

    // -------------------------------------------------------------------------
    // KsuDaemonControl (optimistic locking with single 409 retry)
    // -------------------------------------------------------------------------

    override suspend fun testConnection(): Result<KsuDaemonSnapshot> {
        val conn = currentConnection()
        val test = synchronized(stateLock) {
            if (!isCurrentConnection(conn)) return Result.failure(IOException("stale_connection"))
            val check = ConnectionTest(activeTest?.previous ?: _snapshot.value.connectionStatus)
            activeTest = check
            _snapshot.value = _snapshot.value.copy(
                connectionStatus = KsuConnectionStatus.Connecting,
                socketPath = conn.second,
            )
            check
        }
        return try {
            client.ping() // Validates the daemon identity fields and protocol.
            refreshStatusInternal(conn, test = test)
        } catch (e: CancellationException) {
            synchronized(stateLock) {
                if (ownsReadbackLocked(conn, test)) {
                    // Restoring the stable snapshot must not make earlier passive
                    // polls current again when both owners are null.
                    readbackEpoch.incrementAndGet()
                    activeTest = null
                    _snapshot.value = _snapshot.value.copy(connectionStatus = test.previous)
                }
            }
            throw e
        } catch (e: Exception) {
            synchronized(stateLock) {
                if (!ownsReadbackLocked(conn, test)) return Result.failure(IOException("stale_connection"))
                applyConnectionFailureLocked(e, conn)
            }
            Result.failure(e)
        }
    }

    override suspend fun updateSocketPath(path: String) {
        val normalized = path.trim().ifEmpty { KsuDaemonSnapshot.DEFAULT_KSU_SOCKET_PATH }
        val conn = synchronized(clientLock) {
            if (normalized == currentSocketPath) return
            currentSocketPath = normalized
            cachedClient = null
            lastStatus = null
            loadedPerApp = null
            val nextGen = bindingCounter.incrementAndGet()
            nextGen to normalized
        }
        saveSocketPath(normalized)
        synchronized(stateLock) {
            readbackEpoch.incrementAndGet()
            activeTest = null
            reconcilePollsRemaining.set(0)
            lastTransition = null
            _pendingStart.value = null
            stopTrafficStreamLocked()
            stopTransitionPollingLocked()
            _snapshot.value = KsuDaemonSnapshot(
                connectionStatus = KsuConnectionStatus.Unknown,
                socketPath = normalized,
            )
            _lifecycle.value = VpnLifecycle(
                state = ServiceState.Idle,
                binding = conn.first,
                unixSocketPath = normalized,
            )
            _state.value = ServiceState.Idle
            _profilesFlow.value = emptyList()
            _profileName.value = ""
            _serviceIssue.value = null
            _traffic.value = TrafficStats()
        }
        refreshStatusInternal(conn)
        if (isCurrentConnection(conn)) {
            runCatching { refreshProfilesInternal(conn) }
        }
    }

    override suspend fun resetSocketPath() {
        clearSocketPath()
        updateSocketPath(KsuDaemonSnapshot.DEFAULT_KSU_SOCKET_PATH)
    }

    override suspend fun setProxyMode(mode: KsuProxyMode): Result<KsuDaemonSnapshot> =
        patchWithRetry(fieldSelector = { it.mode }) { rev ->
            KsuSettingsPatch(expectedRevision = rev, mode = mode.wire)
        }

    override suspend fun setSystemProxyAutoSet(enabled: Boolean): Result<KsuDaemonSnapshot> =
        patchWithRetry(fieldSelector = { it.systemProxyAutoSet }) { rev ->
            KsuSettingsPatch(expectedRevision = rev, systemProxyAutoSet = enabled)
        }

    override suspend fun setPorts(mixedPort: Int, tproxyPort: Int): Result<KsuDaemonSnapshot> =
        patchWithRetry(fieldSelector = { it.mixedPort to it.tproxyPort }) { rev ->
            KsuSettingsPatch(expectedRevision = rev, mixedPort = mixedPort, tproxyPort = tproxyPort)
        }

    override suspend fun refreshNetworkStatus(): Result<KsuDaemonSnapshot> =
        refreshStatusInternal(suppressTransientTimeoutDisconnect = true)

    override suspend fun setAllowLan(enabled: Boolean): Result<KsuDaemonSnapshot> {
        val base = snapshot.value
        val explicit = base.lan?.explicit ?: return Result.failure(IOException("scoped_lan_unsupported"))
        return setLanPolicy(base, KsuLanMode.EXPLICIT, explicit.copy(enabled = enabled))
    }

    override suspend fun setLanPolicy(
        base: KsuDaemonSnapshot,
        mode: KsuLanMode,
        policy: KsuLanPolicy,
    ): Result<KsuDaemonSnapshot> {
        val lan = base.lan ?: return Result.failure(IOException("scoped_lan_unsupported"))
        val conn = lan.binding to base.socketPath
        val current = snapshot.value
        if (!isCurrentConnection(conn) || current.connectionStatus != KsuConnectionStatus.Connected ||
            current.pid != base.pid || current.lan == null || !current.allowAppManage
        ) return Result.failure(IOException("stale_connection"))
        if (policy.enabled && policy.interfaces.isEmpty()) return Result.failure(IOException("selection_required"))
        if (policy.enabled && mode == KsuLanMode.FORWARD && current.desiredMode != KsuProxyMode.TPROXY) {
            return Result.failure(IOException("unsupported_mode"))
        }
        // Send one card only and keep its original revision. A stale editor must
        // never silently reapply an old interface selection after a mode change.
        val result = patchWithRetry(
            expectedBaseRev = base.revision,
            fieldSelector = { Unit },
            strictConnection = conn,
        ) { rev ->
            when (mode) {
                KsuLanMode.EXPLICIT -> KsuSettingsPatch(
                    expectedRevision = rev,
                    explicitEnabled = policy.enabled,
                    lanInterfaces = policy.interfaces,
                )
                KsuLanMode.FORWARD -> KsuSettingsPatch(
                    expectedRevision = rev,
                    forwardEnabled = policy.enabled,
                    forwardInterfaces = policy.interfaces,
                )
            }
        }
        if (result.isFailure) {
            if (result.exceptionOrNull() is KsuRevisionConflictException && isCurrentConnection(conn)) {
                refreshNetworkStatus()
            }
            return result
        }
        val receipt = result.getOrThrow()
        if (receipt.pid != base.pid || receipt.lan?.policy(mode)?.matches(policy) != true) {
            return Result.failure(IOException("policy_mismatch"))
        }
        return result
    }

    override suspend fun restartDaemonRuntime(): Result<KsuDaemonSnapshot> {
        val conn = currentConnection()
        val deferred = scope.async(Dispatchers.IO) {
            beginTransition(conn)
            try {
                val status = client.restartRuntime()
                val snap = applyAuthoritativeStatus(status, conn)
                    ?: return@async Result.failure(IOException("stale_connection"))
                Result.success(snap)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrentConnection(conn)) {
                    refreshStatusInternal(conn, suppressTransientTimeoutDisconnect = true)
                }
                Result.failure(e)
            } finally {
                endTransition(conn)
            }
        }
        return deferred.await()
    }

    private suspend fun <T> patchWithRetry(
        expectedBaseRev: Long? = null,
        fieldSelector: (KsuSettingsDto) -> T,
        expectedFieldValue: T? = null,
        onPersisted: (KsuStatusResponse) -> Unit = {},
        strictConnection: Pair<Long, String>? = null,
        canChangeRuntime: Boolean = true,
        build: (Long) -> KsuSettingsPatch,
    ): Result<KsuDaemonSnapshot> {
        val conn = strictConnection ?: currentConnection()
        val connected = _lifecycle.value.state == ServiceState.Connected
        val tracksTransition = canChangeRuntime && connected
        if (tracksTransition) beginTransition(conn)
        return try {
            // A loaded editor already owns a revision. Fetching another baseline here
            // would turn a write conflict into an unrelated read failure.
            val (initialRev, expectedValue) = if (expectedBaseRev != null) {
                expectedBaseRev to expectedFieldValue
            } else {
                val base = lastStatus ?: client.status()
                base.revision to fieldSelector(base.settings)
            }
            if (!isCurrentConnection(conn)) return Result.failure(IOException("stale_connection"))
            val updated = try {
                client.patchSettings(build(initialRev))
            } catch (conflict: KsuRevisionConflictException) {
                if (strictConnection != null) throw conflict
                val latest = client.status()
                if (!isCurrentConnection(conn)) return Result.failure(IOException("stale_connection"))
                // Only auto-retry when the concurrent write touched a different field.
                if (fieldSelector(latest.settings) != expectedValue) {
                    throw conflict
                }
                client.patchSettings(build(latest.revision))
            }
            val snap = applyAuthoritativeStatus(updated, conn)
                ?: return Result.failure(IOException("stale_connection"))
            synchronized(stateLock) {
                if (!isCurrentConnection(conn)) return Result.failure(IOException("stale_connection"))
                onPersisted(updated)
            }
            val applyError = updated.applyError?.takeIf(String::isNotBlank)
            if (applyError != null) {
                Result.failure(IOException(applyError))
            } else {
                Result.success(snap)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrentConnection(conn) && e !is KsuRevisionConflictException) {
                refreshStatusInternal(conn, suppressTransientTimeoutDisconnect = connected)
            }
            Result.failure(e)
        } finally {
            if (tracksTransition) endTransition(conn)
        }
    }

    // -------------------------------------------------------------------------
    // Stores delegating 1:1 to daemon SSOT
    // -------------------------------------------------------------------------

    private suspend fun refreshProfilesInternal(
        conn: Pair<Long, String> = currentConnection(),
    ): List<ProfileRecord> {
        val rows = client.listProfiles().map(KsuProfileDto::toRecord)
        if (isCurrentConnection(conn)) {
            _profilesFlow.value = rows
        }
        return rows
    }

    private suspend fun <T> profileMutation(conn: Pair<Long, String>, send: suspend () -> T): T = try {
        send().also { if (!isCurrentConnection(conn)) throw IOException("stale_connection") }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        // A rejected reload can still have retired and restored a different run.
        if (isCurrentConnection(conn)) refreshStatusInternal(conn)
        throw error
    }

    override val profiles: MeowzProfileStore = object : MeowzProfileStore {
        override fun observeAll(): Flow<List<ProfileRecord>> = _profilesFlow.asStateFlow()

        override fun observeSelected(): Flow<ProfileRecord?> =
            _profilesFlow.map { rows -> rows.firstOrNull { it.selected } }

        override suspend fun getAll(): List<ProfileRecord> =
            runCatching { refreshProfilesInternal() }.getOrElse { _profilesFlow.value }

        override suspend fun getById(id: Long): ProfileRecord? =
            client.getProfile(id)?.toRecord()

        override suspend fun getSelected(): ProfileRecord? =
            getAll().firstOrNull { it.selected }

        override suspend fun select(id: Long) {
            val conn = currentConnection()
            val prevRunId = _lifecycle.value.runId
            val tracksTransition = _lifecycle.value.state == ServiceState.Connected
            if (tracksTransition) beginTransition(conn)
            val status = try {
                profileMutation(conn) { client.selectProfile(id) }
            } finally {
                if (tracksTransition) endTransition(conn)
            }
            applyAuthoritativeStatus(status, conn) ?: throw IOException("stale_connection")
            refreshProfilesInternal(conn)
            if (status.runtime.state.equals("connected", ignoreCase = true) &&
                (prevRunId == null || prevRunId == status.runtime.runId)
            ) {
                _reloads.tryEmit(Unit)
            }
        }

        override suspend fun add(name: String, url: String): ProfileRecord {
            val added = client.addSubscription(name, url).toRecord()
            refreshProfilesInternal()
            return added
        }

        override suspend fun addLocal(name: String, yamlContent: String): ProfileRecord {
            val added = client.addLocal(name, yamlContent).toRecord()
            refreshProfilesInternal()
            return added
        }

        override suspend fun duplicate(id: Long, name: String): ProfileRecord? {
            val copy = client.duplicateProfile(id, name)?.toRecord() ?: return null
            refreshProfilesInternal()
            return copy
        }

        override suspend fun update(id: Long, name: String, url: String) {
            client.updateProfile(id, name, url)
            refreshProfilesInternal()
        }

        override suspend fun setAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int) {
            client.setAutoUpdate(id, enabled, intervalHours)
            refreshProfilesInternal()
        }

        override suspend fun delete(id: Long) {
            val conn = currentConnection()
            client.deleteProfile(id)
            // Deleting the active profile also stops the daemon's current runtime.
            refreshStatusInternal(conn)
            refreshProfilesInternal(conn)
        }

        override suspend fun refresh(id: Long, onlyIfUnedited: Boolean): SubscriptionRefresh {
            val conn = currentConnection()
            val tracksTransition = _lifecycle.value.state == ServiceState.Connected
            if (tracksTransition) beginTransition(conn)
            val result = try {
                profileMutation(conn) { client.refreshProfile(id, onlyIfUnedited).toRefresh() }
            } finally {
                if (tracksTransition) endTransition(conn)
            }
            if (tracksTransition) refreshStatusInternal(conn)
            refreshProfilesInternal(conn)
            return result
        }

        override suspend fun updateYaml(expected: ProfileRecord, yaml: String): ProfileRecord =
            editYaml(expected) { client.updateYaml(expected, yaml) }

        override suspend fun revertYaml(expected: ProfileRecord): ProfileRecord =
            editYaml(expected) { client.revertYaml(expected) }

        private suspend fun editYaml(expected: ProfileRecord, commit: suspend () -> KsuProfileDto): ProfileRecord {
            val conn = currentConnection()
            // Check the editor snapshot for older daemons too. The daemon repeats this check at commit.
            val current = client.getProfile(expected.id) ?: throw java.io.IOException("profile_missing")
            if (current.id != expected.id || current.url != expected.url ||
                current.lastUpdated != expected.lastUpdated || current.yamlContent != expected.yamlContent ||
                current.yamlBackup != expected.yamlBackup
            ) throw java.io.IOException("profile_changed")
            val tracksTransition = _lifecycle.value.state == ServiceState.Connected
            if (tracksTransition) beginTransition(conn)
            val result = try {
                if (!isCurrentConnection(conn)) throw IOException("stale_connection")
                profileMutation(conn) { commit().toRecord() }
            } finally {
                if (tracksTransition) endTransition(conn)
            }
            if (tracksTransition) refreshStatusInternal(conn)
            refreshProfilesInternal(conn)
            return result
        }

        override suspend fun saveSelectedProxy(id: Long, proxyName: String, isCurrent: () -> Boolean) {
            if (isCurrent()) {
                client.saveSelectedProxy(id, proxyName)
            }
        }
    }

    override val configValidator: MeowzConfigValidator = object : MeowzConfigValidator {
        override suspend fun validate(
            yaml: String,
            dns: DnsSettings,
            wireOverride: DnsWireOverride,
        ): String? = client.validateConfig(yaml, dns.encode(), wireOverride.wire())

        override suspend fun validateStructure(yaml: String): String? =
            client.validateProfileStructure(yaml)

        override suspend fun previewProfileOverrides(yaml: String): ProfileOverrideValues? =
            runCatching { client.previewProfileOverrides(yaml)?.let(ProfileOverrideValues::parseJson) }.getOrNull()

        override suspend fun checkFallbackGeoIp(): Boolean =
            runCatching { client.isFallbackGeoIpAvailable() }.getOrDefault(false)
    }

    override val perApp: MeowzPerAppStore = object : MeowzPerAppStore {
        override suspend fun load(): PerAppConfig {
            val conn = currentConnection()
            val epoch = readbackEpoch.get()
            val status = client.status()
            synchronized(stateLock) {
                if (!isCurrentConnection(conn) || epoch != readbackEpoch.get()) throw IOException("stale_connection")
                loadedPerApp = status.revision to status.settings.perApp
            }
            return status.settings.perApp.toModel()
        }

        override suspend fun save(config: PerAppConfig) {
            val base = loadedPerApp
            val requested = KsuPerAppDto.from(config)
            patchWithRetry(
                expectedBaseRev = base?.first,
                fieldSelector = { it.perApp },
                expectedFieldValue = base?.second,
                onPersisted = { status ->
                    // A durable write followed by an apply error still advances the
                    // revision. Let the next explicit Save retry the same setting.
                    if (status.settings.perApp == requested) loadedPerApp = status.revision to requested
                },
            ) { rev ->
                KsuSettingsPatch(expectedRevision = rev, perApp = requested)
            }.getOrThrow()
        }

        override suspend fun inspectApplicationRules(
            mode: String,
            packages: Set<String>,
        ): Map<String, HostedAppCaptureIssue> = emptyMap()
    }

    override val overrides: MeowzOverrideStore = object : MeowzOverrideStore {
        override suspend fun load(profileId: Long?): ConfigurationOverride =
            client.loadOverride(profileId)

        override suspend fun saveSection(
            profileId: Long?,
            section: OverrideSection,
            expected: ConfigurationOverride,
            candidate: ConfigurationOverride,
        ): ConfigurationOverride = client.saveOverrideSection(profileId, section, expected, candidate)
    }

    override val routeModes: MeowzRouteModeStore = object : MeowzRouteModeStore {
        override suspend fun load(): RouteMode? =
            runCatching { client.status().settings.routeMode?.let(RouteMode::fromWire) }
                .getOrNull()

        override suspend fun save(mode: RouteMode) = persistNextRouteMode(mode)

        override suspend fun clear() = persistNextRouteMode(null)

        private suspend fun persistNextRouteMode(mode: RouteMode?) {
            // Home changes live routes through /configs. Advanced shares this
            // store but must never re-route an active session, even on clear.
            val expected = mode?.wire
            var matched = false
            patchWithRetry(
                fieldSelector = { it.routeMode },
                onPersisted = { matched = it.settings.routeMode == expected },
                canChangeRuntime = false,
            ) { rev ->
                KsuSettingsPatch(expectedRevision = rev, nextRouteMode = expected.orEmpty())
            }.getOrThrow()
            // Older daemons can return HTTP 200 for an unknown field. Never
            // fall back to a legacy write that would change the live tunnel.
            if (!matched) throw IOException("next_route_mode_not_persisted")
        }
    }

    override val reloadEvents: MeowzReloadEvents = object : MeowzReloadEvents {
        override val reloads: SharedFlow<Unit> = _reloads.asSharedFlow()
        override val rejected: SharedFlow<String> = _rejected.asSharedFlow()
    }

    override val trafficHistory: MeowzTrafficHistoryStore = object : MeowzTrafficHistoryStore {
        override suspend fun periods(): TrafficPeriods {
            val conn = currentConnection()
            val response = client.readDailyTraffic()
            if (!isCurrentConnection(conn)) throw IOException("stale_connection")
            return TrafficPeriods(response.today.toModel(), response.thisMonth.toModel())
        }

        override suspend fun today(): TrafficTotals = periods().today

        override suspend fun thisMonth(): TrafficTotals = periods().thisMonth

        override suspend fun prune(keepDays: Long) = Unit
    }

    override val logbook: MeowzLogbookStore = object : MeowzLogbookStore {
        override suspend fun read(
            before: Long,
            since: Long,
            limit: Int,
            level: LogbookLevel?,
            kind: String?,
        ): LogbookPage = client.readLogbook(before, since, limit, level, kind)
    }

    override val trafficLedger: MeowzTrafficLedgerStore = object : MeowzTrafficLedgerStore {
        override suspend fun read(
            from: Long,
            to: Long,
            by: TrafficGroup,
            host: String?,
            app: String?,
            policy: String?,
            network: String?,
            order: TrafficOrder,
            limit: Int?,
            offset: Int,
        ): TrafficReport = client.readTrafficLedger(
            from = LocalDate.ofEpochDay(from).toString(),
            to = LocalDate.ofEpochDay(to).toString(),
            by = by,
            host = host,
            app = app,
            policy = policy,
            network = network,
            order = order,
            limit = limit,
            offset = offset,
        )

        override suspend fun clear(): Boolean =
            runCatching { client.clearTrafficLedger() }.getOrDefault(false)
    }

    override val ipGeo: MeowzIpGeoStore = object : MeowzIpGeoStore {
        override suspend fun lookup(ip: String): IpGeo =
            runCatching { client.lookupIpGeo(ip) }.getOrDefault(IpGeo())
    }

    override val faultDiagnostics: MeowzFaultDiagnosticsStore = object : MeowzFaultDiagnosticsStore {
        override fun recordUiFault(kind: FaultKind, code: Int) = Unit

        override suspend fun read(): List<FaultEvent> =
            client.readDiagnostics().events.mapNotNull(KsuFaultEventDto::toModel)

        override suspend fun clear() {
            client.clearDiagnostics()
        }
    }

    override val tunAddress: MeowzTunAddressStore = object : MeowzTunAddressStore {
        override suspend fun isSupported(): Boolean =
            lastStatus?.capabilities?.tunSupported
                ?: runCatching { client.status().capabilities.tunSupported }
                    .getOrDefault(false)

        override suspend fun load(): TunAddressPlan {
            val dto = (lastStatus ?: runCatching { client.status() }.getOrNull())
                ?.settings?.tunAddressPlan
            return dto?.let { TunAddressPlan.parse(it.ipv4Subnet, it.ipv6Subnet) } ?: TunAddressPlan.DEFAULT
        }

        override suspend fun save(plan: TunAddressPlan) {
            patchWithRetry(fieldSelector = { it.tunAddressPlan }) { rev ->
                KsuSettingsPatch(
                    expectedRevision = rev,
                    tunAddressPlan = KsuTunPlanDto(plan.ipv4Subnet, plan.ipv6Subnet),
                )
            }.getOrThrow()
        }
    }

    override val startOnBoot: StartOnBootController = object : StartOnBootController {
        override val enabled: StateFlow<Boolean> = _startOnBootEnabled.asStateFlow()

        override suspend fun set(enabled: Boolean) {
            patchWithRetry(fieldSelector = { it.startOnBoot }) { rev ->
                KsuSettingsPatch(expectedRevision = rev, startOnBoot = enabled)
            }.getOrThrow()
        }
    }

    override val dnsPreference: DnsPreference by lazy {
        DnsPreference(
            loadSaved = {
                val resp = client.loadDns()
                if (resp.invalid) {
                    SavedDnsPreference(invalid = true)
                } else if (resp.settingsJson.isBlank()) {
                    SavedDnsPreference()
                } else {
                    runCatching { SavedDnsPreference(DnsSettings.decode(resp.settingsJson)) }
                        .getOrElse { SavedDnsPreference(invalid = true) }
                }
            },
            commit = ::applyDnsSettings,
            readStatus = ::dnsStatus,
        )
    }

    override suspend fun readEngineVersion(): String =
        runCatching { client.ping().engineVersion }.getOrDefault(_snapshot.value.engineVersion)

    override fun isRoutedViaTunnel(context: Context): Boolean {
        val status = lastStatus ?: return false
        if (status.runtime.toServiceState() != ServiceState.Connected) return false
        val actual = status.runtime.actualMode?.let(KsuProxyMode::fromWire) ?: return false
        if (actual == KsuProxyMode.SYSTEM_PROXY) return false
        val perApp = status.settings.perApp.toModel()
        if (perApp.packages.isEmpty()) return true
        val pkg = context.packageName
        return when (perApp.mode) {
            PerAppMode.Proxy -> pkg in perApp.packages
            PerAppMode.Bypass -> pkg !in perApp.packages
        }
    }

    override fun onAppCreate(application: Application) {
        onAppStart()
    }

    override fun onMainActivityCreate(activity: Activity) = Unit

    private companion object {
        const val DEFAULT_TRANSITION_POLL_INTERVAL_MS = 300L
        const val DEFAULT_INITIAL_POLL_DELAY_MS = 40L
        const val MAX_TIMEOUT_RECONCILE_POLLS = 20

        fun isTimeoutFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }
                .any { it is SocketTimeoutException || it is InterruptedIOException }

        fun KsuConnectionStatus.isHardOfflineFailure(): Boolean =
            this is KsuConnectionStatus.SocketMissing ||
                this is KsuConnectionStatus.PermissionDenied ||
                this is KsuConnectionStatus.PeerAuthFailed ||
                this is KsuConnectionStatus.CleartextBlocked
    }
}
