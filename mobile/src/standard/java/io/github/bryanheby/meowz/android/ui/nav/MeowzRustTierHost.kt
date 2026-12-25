package io.github.bryanheby.meowz.android.ui.nav

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.bg.BaseService
import io.github.bryanheby.meowz.android.bg.HostedAppCaptureIssue
import io.github.bryanheby.meowz.android.bg.VpnService
import io.github.bryanheby.meowz.android.bg.hostedAppCaptureIssues
import io.github.bryanheby.meowz.android.boot.StartOnBoot
import io.github.bryanheby.meowz.android.core.BuildConfig
import io.github.bryanheby.meowz.android.preference.MeowzRustTierPortSettings
import io.github.bryanheby.meowz.android.preference.forgetNetwork
import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import io.github.bryanheby.meowz.android.vpn.VpnStateRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.rusttier.android.HostedBootAutoConnectStore
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.perapp.AtomicPerAppStore
import org.rusttier.android.perapp.PerAppPolicy
import org.rusttier.android.sdkui.HostedPortForwardingHostAdapter
import org.rusttier.android.sdkui.HostedPortForwardingRuntimeBridge
import org.rusttier.android.sdkui.HostedPortForwardingRuntimeSnapshot
import org.rusttier.android.sdkui.HostedStartOnBootHostAdapter
import org.rusttier.android.ui.ConnectionState
import org.rusttier.android.ui.LocalMoonStore
import org.rusttier.android.ui.LocalPeerNameStore
import org.rusttier.android.ui.LocalProfileStore
import org.rusttier.android.ui.MoonEndpointRow
import org.rusttier.android.ui.MoonEntry
import org.rusttier.android.ui.MoonProbeState
import org.rusttier.android.ui.MoonSpeedPath
import org.rusttier.android.ui.Peer
import org.rusttier.android.ui.PeerIp
import org.rusttier.android.ui.PeerNameSettings
import org.rusttier.android.ui.PeerSpeedState
import org.rusttier.android.ui.PerAppRuntimeSummary
import org.rusttier.android.ui.PerAppSelectionInspection
import org.rusttier.android.ui.Profile
import org.rusttier.android.ui.RoutingPolicyCapabilities
import org.rusttier.android.ui.RustTierCopyStyle
import org.rusttier.android.ui.RustTierHost
import org.rusttier.android.ui.RustTierHostCapabilities
import org.rusttier.android.ui.RustTierPerAppHost
import org.rusttier.android.ui.RustTierPortForwardingHost
import org.rusttier.android.ui.RustTierRouteReviewHost
import org.rusttier.android.ui.RustTierStartOnBootHost
import org.rusttier.android.ui.SpeedLive
import org.rusttier.android.ui.SpeedMeasurement
import org.rusttier.android.ui.SpeedSupport
import org.rusttier.android.ui.SpeedSupportTarget

@Composable
internal fun ObserveMeowzRustTier(host: MeowzRustTierHost) {
    if (!BuildConfig.RUSTTIER_PRIVATE_TRIAL) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, host) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            host.vpn.state.collectLatest { status ->
                if (status != io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) {
                    host.onDisconnected()
                    return@collectLatest
                }
                try {
                    while (isActive) {
                        val raw = host.vpn.rustTierTrialUiSnapshot(host.shouldObservePeers())
                        val receipt = RustTierTrialUiReceipt.decode(raw, 1L)
                        host.onReceipt(receipt)
                        delay(if (host.shouldFastPoll()) 250L else 1_000L)
                    }
                } finally {
                    host.onDisconnected()
                }
            }
        }
    }
}

internal class MeowzRustTierPerAppHost(
    private val appContext: Context,
    private val store: AtomicPerAppStore,
    private val hostedMode: StateFlow<HostedVpnModeState?>,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RustTierPerAppHost {
    private val supported = Build.VERSION.SDK_INT >= 33
    private val policyState = MutableStateFlow(PerAppPolicy())
    private val summaryState = MutableStateFlow(PerAppRuntimeSummary(supported = supported))
    override val summaryFlow: StateFlow<PerAppRuntimeSummary> = summaryState.asStateFlow()
    override val pruneUninstalledOnOpen: Boolean = false
    override val showIncludeRootOption: Boolean = false

    init {
        scope.launch {
            refresh()
            combine(policyState, hostedMode) { policy, hosted ->
                buildSummary(policy, hosted)
            }.collect { summaryState.value = it }
        }
    }

    suspend fun refresh() {
        try {
            val loaded = withContext(ioDispatcher) { store.load() }
            policyState.value = loaded
            summaryState.value = buildSummary(loaded, hostedMode.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            summaryState.value = summaryState.value.copy(
                lastError = error.message?.takeIf(String::isNotBlank) ?: error::class.java.simpleName,
            )
        }
    }

    override suspend fun loadSummary(): PerAppRuntimeSummary = withContext(ioDispatcher) {
        val loaded = store.load()
        policyState.value = loaded
        buildSummary(loaded, hostedMode.value).also { summaryState.value = it }
    }

    override suspend fun savePolicy(policy: PerAppPolicy): Result<PerAppRuntimeSummary> =
        withContext(ioDispatcher) {
            runCatching {
                val canonical = policy.normalized()
                store.save(canonical)
                policyState.value = canonical
                buildSummary(canonical, hostedMode.value).also { summaryState.value = it }
            }
        }

    override suspend fun inspectSelection(policy: PerAppPolicy): PerAppSelectionInspection =
        withContext(ioDispatcher) {
            if (policy.packages.isEmpty()) return@withContext PerAppSelectionInspection()
            val issues = hostedAppCaptureIssues(appContext, policy.mode.key, policy.packages)
            val shared = issues.filterValues { it == HostedAppCaptureIssue.SharedPolicyConflict }.keys.sorted()
            val unresolved = issues.filterValues { it != HostedAppCaptureIssue.SharedPolicyConflict }.keys.sorted()
            PerAppSelectionInspection(
                unresolvedPackages = unresolved,
                sharedUidPackages = shared,
            )
        }

    private fun buildSummary(policy: PerAppPolicy, hosted: HostedVpnModeState?): PerAppRuntimeSummary {
        val applied = if (hosted?.actualRustTier == true) {
            hosted.rustTierAppPolicy == appPolicyFingerprint(policy.mode.key, policy.packages)
        } else {
            null
        }
        return PerAppRuntimeSummary(
            policy = policy,
            supported = supported,
            enforced = hosted?.actualRustTier == true,
            liveAppliesImmediately = false,
            appliedToCurrentSession = applied,
            ruleCount = policy.packages.size,
        )
    }
}

class MeowzRustTierHost(
    context: Context,
    internal val vpn: VpnStateRepository,
    private val scope: CoroutineScope,
) : RustTierHost {
    private val appContext = context.applicationContext
    private val profileStore = LocalProfileStore(appContext, preferencesPrefix = "rtui_")
    private val peerNameStore = LocalPeerNameStore(appContext, { _, _, _ -> }, preferencesPrefix = "rtui_")
    private val draftStore by lazy { MeowzRustTierPortSettings.drafts }
    private val preferenceStore by lazy { MeowzRustTierPortSettings.preferences }
    private val bootStore by lazy { MeowzRustTierPortSettings.bootAutoConnect }
    private val perAppStore by lazy { AtomicPerAppStore.default(appContext) }

    private val _connection = MutableStateFlow(ConnectionState())
    override val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    override val profiles: StateFlow<List<Profile>> = profileStore.entries

    override val capabilities = RustTierHostCapabilities(
        supportsMultiNetwork = false,
        routingPolicy = RoutingPolicyCapabilities(
            allowManaged = false,
            allowGlobal = false,
            allowDefault = false,
            allowDns = false,
            showDnsHint = false,
        ),
        supportsSpeedResponderToggle = false,
        supportsPeerSpeedTest = true,
        supportsPeerIpLookup = false,
        supportsOidcSignIn = false,
        showAppearanceSetting = false,
        requiresVpnConsent = true,
        requiresNotificationPermissionPrompt = true,
        captureSpeedSequence = false,
        copyStyle = RustTierCopyStyle.Hosted,
    )

    override val peerNames: StateFlow<PeerNameSettings> = peerNameStore.view

    private val moonStore = LocalMoonStore(
        context = appContext,
        onRefreshPeers = ::enqueuePeerRefresh,
        onAddMoon = { editsJson, _, _, _, _ -> enqueueUpdateMoons(editsJson) },
        onRemoveMoon = { editsJson, _ -> enqueueUpdateMoons(editsJson) },
        onPreferEndpoint = { _, _, _ -> },
        onProbeMoon = ::startMoonProbe,
        preferencesPrefix = "rtui_",
    )

    override val moons: StateFlow<List<MoonEntry>> = moonStore.view
    override val moonProbes: StateFlow<Map<String, MoonProbeState>> = moonStore.probes
    override val moonsRefreshing: StateFlow<Boolean> = moonStore.refreshing

    private val _speedResponder = MutableStateFlow(false)
    override val speedResponder: StateFlow<Boolean> = _speedResponder.asStateFlow()

    private val _speedSupport = MutableStateFlow<Map<SpeedSupportTarget, SpeedSupport>>(emptyMap())
    override val speedSupport: StateFlow<Map<SpeedSupportTarget, SpeedSupport>> = _speedSupport.asStateFlow()

    private val _speedTestState = MutableStateFlow<PeerSpeedState?>(null)
    override val speedTestState: StateFlow<PeerSpeedState?> = _speedTestState.asStateFlow()

    private val _uiMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val uiMessages: SharedFlow<String> = _uiMessages.asSharedFlow()

    private val startOnBootHost = HostedStartOnBootHostAdapter(
        context = appContext,
        store = bootStore,
        supported = Build.VERSION.SDK_INT >= 33,
        onApplySystemState = { enabled ->
            StartOnBoot.setEnabled(appContext, enabled, rustTier = true)
        },
    )
    override val startOnBoot: RustTierStartOnBootHost = startOnBootHost

    private val perAppHost = MeowzRustTierPerAppHost(
        appContext = appContext,
        store = perAppStore,
        hostedMode = vpn.hostedMode,
        scope = scope,
    )
    override val perApp: RustTierPerAppHost = perAppHost

    private val portRuntimeState = MutableStateFlow(
        HostedPortForwardingRuntimeSnapshot(supported = Build.VERSION.SDK_INT >= 33),
    )

    private val portBridge = object : HostedPortForwardingRuntimeBridge {
        override val runtimeState: StateFlow<HostedPortForwardingRuntimeSnapshot> = portRuntimeState.asStateFlow()

        override suspend fun enablePersistent(
            configurationGeneration: Long,
            entrance: String?,
            expectedPreferenceRevision: Long,
        ): String? = withContext(Dispatchers.IO) {
            val receipt = latestReceipt.get() ?: return@withContext "stale_owner"
            val installation = receipt.servicePorts?.installation ?: return@withContext "stale_owner"
            val args = JSONObject()
                .put("preferenceRevision", expectedPreferenceRevision)
                .put("installation", installation)
                .put("configuration", configurationGeneration)
            if (entrance != null) args.put("entrance", entrance)
            val reply = vpn.runRustTierTrialUiCommand(
                receipt.owner.attachment,
                receipt.owner.selectionGeneration,
                receipt.owner.physicalEpoch,
                JSONObject().put("op", "enableHostedPortPreference").put("args", args).toString(),
            ) ?: return@withContext "stale_owner"
            runCatching {
                val json = JSONObject(reply)
                if (json.optBoolean("ok")) null else json.optString("error").ifBlank { "backend_error" }
            }.getOrDefault("backend_error")
        }

        override suspend fun disablePersistent(expectedPreferenceRevision: Long): String? =
            withContext(Dispatchers.IO) {
                val receipt = latestReceipt.get()
                val args = JSONObject().put("preferenceRevision", expectedPreferenceRevision)
                val reply = vpn.runRustTierTrialUiCommand(
                    receipt?.owner?.attachment ?: 0L,
                    receipt?.owner?.selectionGeneration ?: 0L,
                    receipt?.owner?.physicalEpoch ?: 0L,
                    JSONObject().put("op", "disableHostedPortPreference").put("args", args).toString(),
                )
                if (reply != null) {
                    return@withContext runCatching {
                        val json = JSONObject(reply)
                        if (json.optBoolean("ok")) null else json.optString("error").ifBlank { "backend_error" }
                    }.getOrDefault("backend_error")
                }
                val current = preferenceStore.load()
                current.issue?.let { return@withContext preferenceIssueCode(it) }
                when (val saved = preferenceStore.disable(current)) {
                    is org.rusttier.android.HostedPortPreferenceStore.WriteResult.Saved -> "withdrawal_unconfirmed"
                    is org.rusttier.android.HostedPortPreferenceStore.WriteResult.Changed ->
                        if (saved.current.desired == null && saved.current.issue == null) "withdrawal_unconfirmed"
                        else "preference_changed"
                    is org.rusttier.android.HostedPortPreferenceStore.WriteResult.Failed -> preferenceIssueCode(saved.issue)
                    org.rusttier.android.HostedPortPreferenceStore.WriteResult.InvalidSelection -> "invalid_selection"
                }
            }
    }

    private val portForwardingAdapter by lazy {
        HostedPortForwardingHostAdapter(
            context = appContext,
            draftStore = draftStore,
            preferenceStore = preferenceStore,
            bridge = portBridge,
            scope = scope,
        )
    }
    override val portForwarding: RustTierPortForwardingHost get() = portForwardingAdapter

    override val routeReview: RustTierRouteReviewHost? = null

    private data class QueuedCommand(
        val owner: RustTierTrialUiOwnerKey,
        val op: HostedUiOperation,
        val args: JsonElement,
        val peerRefreshId: String? = null,
        val editTokens: List<String> = emptyList(),
    )

    private data class ActiveMoonCall(
        val request: HostedMoonRequest,
        val owner: RustTierTrialUiOwnerKey,
        val job: Job,
        val isSpeedTest: Boolean,
        val speedTarget: String? = null,
    )

    private val latestReceipt = AtomicReference<RustTierTrialUiReceipt?>(null)
    private val foreground = AtomicBoolean(false)
    private val peerPageVisible = AtomicBoolean(false)
    private val pendingNetworkId = AtomicReference<String?>(null)
    private val lastCommandAt = AtomicReference(0L)
    private val commands = Channel<QueuedCommand>(32)
    private val moonCalls = HostedMoonCallSlot<ActiveMoonCall>()
    private var cursor: RustTierTrialUiEventCursor? = null
    private var lastObservedOwner: RustTierTrialUiOwnerKey? = null
    private var lastConfirmedInstallation: Long? = null
    private var lastReportedFailureKey: String? = null
    private var lastProgressSequence = 0L
    private var switchJob: Job? = null

    init {
        scope.launch(Dispatchers.IO) {
            for (command in commands) {
                val receipt = latestReceipt.get()
                if (receipt == null || receipt.owner != command.owner) {
                    withContext(Dispatchers.Main.immediate) {
                        if (command.peerRefreshId != null) {
                            finishPeerRefresh(command.peerRefreshId, HostedPeerRefreshResult.Cancelled)
                        } else if (command.op == HostedUiOperation.ViewMoons) {
                            moonStore.failRefresh()
                        } else if (command.op == HostedUiOperation.UpdateMoons && command.editTokens.isNotEmpty()) {
                            moonStore.failEdits(command.editTokens, "stale_owner")
                        }
                    }
                    continue
                }
                val result = try {
                    val encoded = RustTierTrialUiCommandWire.encode(command.op, command.args)
                    if (encoded == null) {
                        withContext(Dispatchers.Main.immediate) {
                            if (command.peerRefreshId != null) {
                                finishPeerRefresh(command.peerRefreshId, HostedPeerRefreshResult.Cancelled)
                            } else if (command.op == HostedUiOperation.ViewMoons) {
                                moonStore.failRefresh()
                            } else if (command.op == HostedUiOperation.UpdateMoons && command.editTokens.isNotEmpty()) {
                                moonStore.failEdits(command.editTokens, "invalid_request")
                            }
                        }
                        continue
                    }
                    RustTierTrialUiCommandWire.decode(
                        vpn.runRustTierTrialUiCommand(
                            command.owner.attachment,
                            command.owner.selectionGeneration,
                            command.owner.physicalEpoch,
                            encoded,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    RustTierTrialCommandResult.Failure("backend_error")
                }
                if (command.peerRefreshId != null) {
                    val outcome = RustTierTrialUiCommandWire.peerRefreshResult(command.peerRefreshId, result)
                    withContext(Dispatchers.Main.immediate) {
                        finishPeerRefresh(command.peerRefreshId, outcome)
                    }
                } else if (command.op == HostedUiOperation.ViewMoons) {
                    withContext(Dispatchers.Main.immediate) {
                        val payload = (result as? RustTierTrialCommandResult.Success)?.value as? JsonObject
                        if (payload != null && payload.containsKey("entries") && payload.containsKey("results")) {
                            moonStore.receive(payload.toString())
                        } else {
                            moonStore.failRefresh()
                        }
                    }
                } else if (command.op == HostedUiOperation.UpdateMoons) {
                    withContext(Dispatchers.Main.immediate) {
                        when (result) {
                            is RustTierTrialCommandResult.Success -> {
                                val edits = (result.value as? JsonObject)?.get("editResults") as? JsonObject
                                if (edits != null) {
                                    val encoded = JSONObject()
                                        .put("entries", JSONArray(moonStore.view.value.filterNot { it.queued }.map(MoonEntry::json)))
                                        .put("results", JSONObject(edits.toString()))
                                        .toString()
                                    moonStore.receive(encoded)
                                }
                                val missing = command.editTokens.filter { edits == null || it !in edits }
                                if (missing.isNotEmpty()) {
                                    moonStore.failEdits(missing, "unavailable")
                                }
                            }
                            is RustTierTrialCommandResult.Failure -> {
                                moonStore.failEdits(command.editTokens, result.reason)
                            }
                        }
                    }
                }
            }
        }
        scope.launch {
            peerNameStore.view.collect { settings ->
                _connection.value = applyAliases(_connection.value, settings.peerAliases)
            }
        }
        scope.launch {
            vpn.hostedMode.collect { hosted ->
                if (hosted == null) return@collect
                val failureCode = hosted.reviewFailure ?: hosted.rustTierFailure
                if (failureCode != null && !hosted.actualRustTier) {
                    val key = "${hosted.generation}:$failureCode"
                    if (key != lastReportedFailureKey) {
                        lastReportedFailureKey = key
                        pendingNetworkId.set(null)
                        _connection.value = offlineConnection()
                        if (failureCode != "superseded") {
                            _uiMessages.tryEmit(appContext.getString(R.string.rt_hosted_connect_failed))
                        }
                    }
                }
            }
        }
    }

    internal fun shouldObservePeers(): Boolean = foreground.get() && peerPageVisible.get()

    internal fun shouldFastPoll(): Boolean =
        shouldObservePeers() ||
            moonCalls.active != null ||
            (SystemClock.elapsedRealtime() - lastCommandAt.get() < 45_000L)

    override fun onForegroundChanged(visible: Boolean, observePeers: Boolean) {
        foreground.set(visible)
        peerPageVisible.set(observePeers)
    }

    fun onTabOpened() {
        scope.launch {
            startOnBootHost.refresh()
            perAppHost.refresh()
            portForwardingAdapter.loadSummary()
        }
    }

    internal suspend fun onReceipt(receipt: RustTierTrialUiReceipt?) {
        if (receipt == null) {
            onDisconnected()
            return
        }
        val previousOwner = lastObservedOwner
        val ownerChanged = previousOwner != receipt.owner
        latestReceipt.set(receipt)
        if (ownerChanged) {
            lastObservedOwner = receipt.owner
            cursor = RustTierTrialUiEventCursor(receipt.owner)
            moonCalls.active?.let { cancelActiveMoonCall(it, user = false) }
            if (HostedUiOperation.ViewMoons in receipt.support) {
                enqueue(receipt.owner, HostedUiOperation.ViewMoons, JsonObject(emptyMap()))
            }
        }

        val eventCursor = cursor
        if (eventCursor != null) {
            for (event in eventCursor.take(receipt)) {
                if (event.kind == "moons") {
                    withContext(Dispatchers.Main.immediate) {
                        moonStore.receive(event.payload.toString())
                    }
                }
            }
        }

        val decoded = decodeConnection(receipt.connection, peerNameStore.view.value.peerAliases)
        if (decoded.selectedProfiles.isNotEmpty()) {
            val activeProfile = decoded.profiles[pendingNetworkId.get()]
            if (activeProfile != null && activeProfile.status != "DISCONNECTED") {
                pendingNetworkId.set(null)
            }
        }
        _connection.value = decoded

        val activeCall = moonCalls.active
        if (activeCall != null && activeCall.isSpeedTest) {
            val progress = receipt.connection["hostedMoonProgress"] as? JsonObject
            if (progress != null && HostedMoonDiagnosticWire.matchesProgress(activeCall.request, receipt.owner, progress)) {
                updateLiveSpeedProgress(activeCall.request.id, progress)
            }
        }

        val confirmedInstall = receipt.servicePorts?.installation
        if (confirmedInstall != null && confirmedInstall != lastConfirmedInstallation) {
            lastConfirmedInstallation = confirmedInstall
            startOnBootHost.refresh()
        }

        val desiredEntrance = withContext(Dispatchers.IO) {
            preferenceStore.load().desired?.entrance
        }
        updatePortRuntimeSnapshot(receipt, decoded, desiredEntrance)
    }

    internal fun onDisconnected() {
        val hadReceipt = latestReceipt.getAndSet(null) != null
        lastObservedOwner = null
        lastConfirmedInstallation = null
        cursor = null
        moonCalls.active?.let { cancelActiveMoonCall(it, user = false) }
        if (hadReceipt) {
            moonStore.clearProbes()
        } else {
            moonStore.failRefresh()
        }
        _connection.value = offlineConnection()
        portRuntimeState.value = HostedPortForwardingRuntimeSnapshot(
            supported = Build.VERSION.SDK_INT >= 33,
        )
    }

    private fun updatePortRuntimeSnapshot(
        receipt: RustTierTrialUiReceipt,
        decoded: ConnectionState,
        desiredEntrance: String?,
    ) {
        val portReceipt = receipt.servicePorts
        val activeNetwork = receipt.reviewNetwork?.takeIf { portReceipt != null }
        val activeAddresses = activeNetwork
            ?.let { decoded.profiles[it]?.addresses }
            .orEmpty()
            .map { it.substringBefore('/') }
            .filter { '.' in it && ':' !in it }
            .distinct()
        val readback = portReceipt?.let {
            HostedPortControlReadback(it.state, it.authorizationGeneration, it.issue)
        } ?: HostedPortControlReadback()
        portRuntimeState.value = HostedPortForwardingRuntimeSnapshot(
            supported = Build.VERSION.SDK_INT >= 33,
            activeNetworkId = activeNetwork,
            availableEntrances = activeAddresses,
            readback = readback,
            activeConfigurationGeneration = portReceipt?.configurationGeneration?.takeIf { it > 0L },
            boundInterfaceName = portReceipt?.interfaceName,
            boundEntranceAddress = desiredEntrance ?: activeAddresses.singleOrNull(),
        )
    }

    private fun offlineConnection(): ConnectionState {
        val pending = pendingNetworkId.get() ?: return ConnectionState()
        return ConnectionState(
            profileId = pending,
            status = "CONNECTING",
            selectedProfiles = setOf(pending),
            profiles = mapOf(pending to ConnectionState(profileId = pending, status = "CONNECTING")),
        )
    }

    override fun prepareVpnConsent(context: Context, ids: Set<String>): Intent? =
        if (ids.isEmpty()) null else android.net.VpnService.prepare(context)

    override fun configureNetworks(ids: Set<String>) {
        switchJob?.cancel()
        if (ids.isEmpty()) {
            pendingNetworkId.set(null)
            _connection.value = ConnectionState()
            if (!VpnService.leaveRustTier(appContext)) {
                _uiMessages.tryEmit(appContext.getString(R.string.home_vpn_stop_refused))
            }
            return
        }
        val targetId = ids.singleOrNull() ?: return
        val currentActive = latestReceipt.get()?.reviewNetwork
            ?.takeIf { vpn.hostedMode.value?.actualRustTier == true }
        val reviewId = UUID.randomUUID().toString()
        pendingNetworkId.set(targetId)
        _connection.value = offlineConnection()
        if (currentActive != null && currentActive != targetId) {
            switchJob = scope.launch {
                if (!VpnService.leaveRustTier(appContext)) {
                    pendingNetworkId.set(null)
                    _connection.value = ConnectionState()
                    _uiMessages.tryEmit(appContext.getString(R.string.home_vpn_stop_refused))
                    return@launch
                }
                withTimeoutOrNull(5_000L) {
                    vpn.hostedMode.first { it?.actualRustTier != true && it?.desiredRustTier != true }
                }
                if (pendingNetworkId.get() == targetId) {
                    if (!VpnService.startRustTier(appContext, targetId, reviewId)) {
                        pendingNetworkId.set(null)
                        _connection.value = ConnectionState()
                        _uiMessages.tryEmit(appContext.getString(R.string.home_start_refused))
                    }
                }
            }
        } else {
            if (!VpnService.startRustTier(appContext, targetId, reviewId)) {
                pendingNetworkId.set(null)
                _connection.value = ConnectionState()
                _uiMessages.tryEmit(appContext.getString(R.string.home_start_refused))
            }
        }
    }

    override fun saveProfile(profile: Profile, isActive: Boolean) {
        profileStore.save(profile)
    }

    override suspend fun removeProfile(id: String, isActive: Boolean): Boolean = withContext(Dispatchers.IO) {
        val network = id.toULongOrNull(16)?.takeIf { it != 0UL } ?: return@withContext false
        val recovering = vpn.hostedMode.value?.recoveringRustTierNetwork == id
        val serviceActive = vpn.state.value in setOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connected, io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting)
        val removed = if (serviceActive || isActive || recovering) {
            val owner = latestReceipt.get()?.owner
            val command = JSONObject().put("op", "RemoveHostedNetwork").put("network", id).toString()
            val response = vpn.runRustTierTrialUiCommand(
                owner?.attachment ?: 0L,
                owner?.selectionGeneration ?: 0L,
                owner?.physicalEpoch ?: 0L,
                command,
            )
            response != null && runCatching { JSONObject(response).optBoolean("ok") }.getOrDefault(false)
        } else {
            val prefCleared = preferenceStore.forgetNetwork(network.toLong())
            if (prefCleared) forgetBootTarget(network)
            prefCleared
        }
        if (removed) {
            profileStore.remove(id)
            val bootState = startOnBootHost.refresh()
            if (!bootState.enabled) {
                runCatching { StartOnBoot.setEnabled(appContext, false, rustTier = true) }
            }
        }
        removed
    }

    private fun forgetBootTarget(network: ULong) {
        val networkHex = network.toString(16).padStart(16, '0')
        repeat(3) {
            val current = bootStore.load()
            if (current.issue != null || current.target?.networkId != networkHex) return
            when (bootStore.clearTarget(current)) {
                is HostedBootAutoConnectStore.WriteResult.Saved -> return
                is HostedBootAutoConnectStore.WriteResult.Changed -> Unit
                else -> return
            }
        }
    }

    override fun refreshPeers(): Boolean = moonStore.refresh()

    override fun requestPeerIps(peer: String, network: String) = Unit

    override fun savePeerName(peer: String?, name: String?) {
        peerNameStore.save(peer, name)
    }

    override fun addMoon(id: String, seed: String?, name: String?, definitionHex: String?) {
        moonStore.add(id, seed, name.orEmpty(), definitionHex)
    }

    override fun removeMoon(id: String) {
        moonStore.remove(id)
    }

    override fun preferMoonEndpoint(id: String, endpoint: MoonEndpointRow?) {
        moonStore.prefer(id, endpoint)
    }

    override fun probeMoon(id: String, endpoint: MoonEndpointRow?): Boolean = moonStore.probe(id, endpoint)

    override fun inspectMoon(bytes: ByteArray): String? = null

    override fun setSpeedResponder(enabled: Boolean) {
        _speedResponder.value = false
    }

    override fun checkPeerSpeedSupport(target: SpeedSupportTarget, repeat: Boolean) {
        val diagnostics = latestReceipt.get()?.moonDiagnostics
        val isMoonRoot = moons.value.any { entry -> entry.roots.any { it.id == target.peer } }
        val result = if (diagnostics != null && diagnostics.network == target.network && isMoonRoot) {
            SpeedSupport.Moon
        } else {
            SpeedSupport.Unconfirmed
        }
        _speedSupport.value = _speedSupport.value + (target to result)
    }

    override fun cancelPeerSpeedSupport(target: SpeedSupportTarget) {
        _speedSupport.value = _speedSupport.value - target
    }

    override fun startPeerSpeedTest(
        target: String,
        peer: String,
        network: String,
        seconds: Int,
        moon: MoonSpeedPath?,
    ) {
        if (moon == null || moonCalls.active != null) return
        val receipt = latestReceipt.get() ?: return
        val authority = receipt.moonDiagnostics?.takeIf { it.network == network } ?: return
        val revision = moons.value.firstOrNull { it.id == moon.world }?.revision ?: return
        val request = HostedMoonRequest(
            id = UUID.randomUUID().toString(),
            authority = authority,
            target = HostedMoonTarget(moon.world, revision, moon.endpoint.root, moon.endpoint.url),
            action = HostedMoonAction.Both,
            durationMs = seconds.coerceIn(1, 15) * 1_000,
        )
        lastProgressSequence = 0L
        _speedTestState.value = PeerSpeedState(target = target, token = request.id, running = true)
        lastCommandAt.set(SystemClock.elapsedRealtime())
        val job = scope.launch(Dispatchers.IO) {
            val result = try {
                val raw = vpn.runRustTierTrialUiCommand(
                    receipt.owner.attachment,
                    receipt.owner.selectionGeneration,
                    receipt.owner.physicalEpoch,
                    HostedMoonDiagnosticWire.encode(request, cancel = false),
                )
                HostedMoonDiagnosticWire.decode(request, raw)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                HostedMoonResult.Failed(HostedMoonFailure.Unavailable)
            }
            withContext(Dispatchers.Main.immediate) {
                val current = moonCalls.active?.takeIf { it.request === request } ?: return@withContext
                val terminal = moonCalls.finish(current, result) ?: return@withContext
                finishSpeedTest(target, request.id, moon.observedAddress, terminal)
            }
        }
        moonCalls.start(ActiveMoonCall(request, receipt.owner, job, isSpeedTest = true, speedTarget = target))
    }

    override fun cancelPeerSpeedTest(target: String) {
        val active = moonCalls.active?.takeIf { it.isSpeedTest && it.speedTarget == target } ?: return
        cancelActiveMoonCall(active, user = true)
        _speedTestState.value = _speedTestState.value?.takeIf { it.target == target }
            ?.copy(running = false, error = "cancelled")
    }

    override fun clearPeerSpeedTest(target: String?) {
        val active = moonCalls.active?.takeIf {
            it.isSpeedTest && (target == null || it.speedTarget == target)
        }
        if (active != null) cancelActiveMoonCall(active, user = false)
        if (target == null || _speedTestState.value?.target == target) {
            _speedTestState.value = null
        }
    }

    private fun startMoonProbe(id: String, endpoint: MoonEndpointRow?, requestJson: String): Boolean {
        val receipt = latestReceipt.get() ?: return false
        val authority = receipt.moonDiagnostics ?: return false
        if (moonCalls.active != null) return false
        val moon = moonStore.view.value.firstOrNull { it.id == id } ?: return false
        val revision = moon.revision ?: return false
        val targets = if (endpoint != null) listOf(endpoint) else moon.endpoints()
        if (targets.isEmpty()) return false
        val firstTarget = targets.first()
        val initialRequest = HostedMoonRequest(
            id = UUID.randomUUID().toString(),
            authority = authority,
            target = HostedMoonTarget(id, revision, firstTarget.root, firstTarget.url),
            action = HostedMoonAction.Latency,
        )
        lastCommandAt.set(SystemClock.elapsedRealtime())
        val job = scope.launch(Dispatchers.IO) {
            val rows = JSONArray()
            var unavailable = false
            try {
                for ((index, target) in targets.withIndex()) {
                    val req = if (index == 0) initialRequest else HostedMoonRequest(
                        id = UUID.randomUUID().toString(),
                        authority = authority,
                        target = HostedMoonTarget(id, revision, target.root, target.url),
                        action = HostedMoonAction.Latency,
                    )
                    val response = vpn.runRustTierTrialUiCommand(
                        receipt.owner.attachment,
                        receipt.owner.selectionGeneration,
                        receipt.owner.physicalEpoch,
                        HostedMoonDiagnosticWire.encode(req, cancel = false),
                    )
                    when (val decoded = HostedMoonDiagnosticWire.decode(req, response)) {
                        is HostedMoonResult.Latency -> rows.put(
                            JSONObject()
                                .put("root", target.root)
                                .put("endpoint", target.url)
                                .put("address", JSONObject.NULL)
                                .put("outcome", "verified")
                                .put("elapsedMs", decoded.elapsedMs),
                        )
                        is HostedMoonResult.Failed -> rows.put(
                            JSONObject()
                                .put("root", target.root)
                                .put("endpoint", target.url)
                                .put("address", JSONObject.NULL)
                                .put("outcome", mapProbeOutcome(decoded.reason))
                                .put("elapsedMs", JSONObject.NULL),
                        )
                        else -> unavailable = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable = true
            }
            withContext(Dispatchers.Main.immediate) {
                val active = moonCalls.active?.takeIf { it.request === initialRequest } ?: return@withContext
                moonCalls.clear(active)
                val encoded = JSONObject()
                    .put("id", id)
                    .put("revision", revision)
                    .put("unavailable", unavailable)
                    .put("results", rows)
                    .toString()
                moonStore.receiveProbe(encoded)
            }
        }
        moonCalls.start(ActiveMoonCall(initialRequest, receipt.owner, job, isSpeedTest = false))
        return true
    }

    private fun cancelActiveMoonCall(call: ActiveMoonCall, user: Boolean) {
        if (!moonCalls.clear(call)) return
        call.job.cancel()
        scope.launch(Dispatchers.IO) {
            runCatching {
                vpn.runRustTierTrialUiCommand(
                    call.owner.attachment,
                    call.owner.selectionGeneration,
                    call.owner.physicalEpoch,
                    HostedMoonDiagnosticWire.encode(call.request, cancel = true, user = user),
                )
            }
        }
    }

    private fun updateLiveSpeedProgress(requestId: String, frame: JsonObject) {
        val current = _speedTestState.value?.takeIf { it.token == requestId && it.running } ?: return
        val observations = frame["observations"] as? JsonArray ?: return
        var live: SpeedLive = current.live
        for (entry in observations) {
            val row = entry as? JsonObject ?: continue
            val seq = (row["sequence"] as? JsonPrimitive)?.longOrNull ?: continue
            if (seq <= lastProgressSequence) continue
            lastProgressSequence = seq
            val update = JSONObject()
            (row["phase"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { update.put("phase", it) }
            (row["elapsedMs"] as? JsonPrimitive)?.longOrNull?.let { update.put("elapsedMs", it) }
            (row["mbps"] as? JsonPrimitive)?.doubleOrNull?.let { update.put("mbps", it) }
            (row["latencyMs"] as? JsonPrimitive)?.doubleOrNull?.let { update.put("latencyMs", it) }
            (row["loadedLatencyMs"] as? JsonPrimitive)?.doubleOrNull?.let { update.put("loadedLatencyMs", it) }
            (row["jitterMs"] as? JsonPrimitive)?.doubleOrNull?.let { update.put("jitterMs", it) }
            live = live.update(update)
        }
        if (live != current.live) {
            _speedTestState.value = current.copy(live = live)
        }
    }

    private fun finishSpeedTest(target: String, token: String, address: String?, result: HostedMoonResult) {
        val current = _speedTestState.value?.takeIf { it.target == target && it.token == token } ?: return
        _speedTestState.value = when (result) {
            is HostedMoonResult.Speed -> {
                val up = result.upload
                val down = result.download
                current.copy(
                    running = false,
                    measurement = SpeedMeasurement(
                        uploadMbps = up?.let { it.bytesReceived.toDouble() * 0.008 / it.durationMs } ?: 0.0,
                        downloadMbps = down?.let { it.bytesReceived.toDouble() * 0.008 / it.durationMs } ?: 0.0,
                        uploadDurationMs = up?.durationMs ?: 0.0,
                        downloadDurationMs = down?.durationMs ?: 0.0,
                        latencyMs = result.latencyMs ?: 0.0,
                        testedAt = System.currentTimeMillis(),
                        address = address,
                    ),
                    error = null,
                    exportedDiagnosticsJson = result.exportReport,
                )
            }
            is HostedMoonResult.Failed -> current.copy(
                running = false,
                error = mapSpeedFailure(result.reason),
                exportedDiagnosticsJson = result.exportReport,
            )
            is HostedMoonResult.Latency -> current.copy(running = false, error = "unavailable")
        }
    }

    private fun enqueuePeerRefresh(): Boolean {
        val receipt = latestReceipt.get() ?: return false
        if (HostedUiOperation.RefreshPeers !in receipt.support) return false
        val requestId = UUID.randomUUID().toString()
        return enqueue(
            receipt.owner,
            HostedUiOperation.RefreshPeers,
            buildJsonObject { put("requestId", requestId) },
            peerRefreshId = requestId,
        )
    }

    private fun enqueueUpdateMoons(editsJson: String) {
        val args = runCatching { Json.parseToJsonElement(editsJson) }.getOrNull() as? JsonArray ?: return
        val tokens = args.mapNotNull { entry ->
            ((entry as? JsonObject)?.get("token") as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
        val receipt = latestReceipt.get()
        if (receipt == null) {
            moonStore.failEdits(tokens, "stale_owner")
            return
        }
        // HostedPeerMoonManagement accepts at most 8 edits per request; chunk larger batches cleanly.
        for (chunk in args.chunked(8)) {
            val chunkTokens = chunk.mapNotNull { entry ->
                ((entry as? JsonObject)?.get("token") as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
            if (!enqueue(receipt.owner, HostedUiOperation.UpdateMoons, JsonArray(chunk), editTokens = chunkTokens)) {
                moonStore.failEdits(chunkTokens, "busy")
            }
        }
    }

    private fun enqueue(
        owner: RustTierTrialUiOwnerKey,
        op: HostedUiOperation,
        args: JsonElement,
        peerRefreshId: String? = null,
        editTokens: List<String> = emptyList(),
    ): Boolean {
        val ok = commands.trySend(QueuedCommand(owner, op, args, peerRefreshId, editTokens)).isSuccess
        if (ok) lastCommandAt.set(SystemClock.elapsedRealtime())
        return ok
    }

    private fun finishPeerRefresh(requestId: String, outcome: HostedPeerRefreshResult) {
        if (outcome == HostedPeerRefreshResult.Success) {
            val receipt = latestReceipt.get()
            if (receipt != null && HostedUiOperation.ViewMoons in receipt.support) {
                enqueue(receipt.owner, HostedUiOperation.ViewMoons, JsonObject(emptyMap()))
            } else if (moonStore.refreshing.value) {
                moonStore.clearProbes()
            }
        } else if (moonStore.refreshing.value) {
            moonStore.clearProbes()
        }
    }

    private fun decodeConnection(json: JsonObject, aliases: Map<String, String>): ConnectionState {
        val nodeId = json.str("nodeId")
        val online = json.bool("online")
        val selectionGeneration = json.long("selectionGeneration") ?: 0L
        val profilesArray = json["profiles"] as? JsonArray ?: JsonArray(emptyList())
        val profilesMap = linkedMapOf<String, ConnectionState>()
        for (entry in profilesArray) {
            val network = entry as? JsonObject ?: continue
            val id = network.str("id") ?: continue
            val addresses = (network["addresses"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
            }
            val managedRoutes = (network["hostedManagedRoutes"] as? JsonArray).orEmpty().mapNotNull { row ->
                val obj = row as? JsonObject ?: return@mapNotNull null
                val dest = obj.str("destination") ?: return@mapNotNull null
                val via = obj.str("via")
                if (via != null) "$dest via $via" else dest
            }
            profilesMap[id] = ConnectionState(
                profileId = id,
                status = network.str("state") ?: "DISCONNECTED",
                nodeId = nodeId,
                interfaceReady = network.bool("hasInterface"),
                online = online,
                networkName = network.str("name"),
                authUrl = network.str("authenticationUrl"),
                hostedOidcRequired = network.bool("hostedOidcRequired"),
                error = network.str("error"),
                addresses = addresses,
                managedRoutes = managedRoutes,
            )
        }
        val peersArray = json["peers"] as? JsonArray ?: JsonArray(emptyList())
        val peersList = peersArray.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val ips = (obj["networkIps"] as? JsonArray).orEmpty().mapNotNull { ipEntry ->
                val ipObj = ipEntry as? JsonObject ?: return@mapNotNull null
                val netId = ipObj.str("networkId") ?: return@mapNotNull null
                val addr = ipObj.str("address") ?: return@mapNotNull null
                PeerIp(netId, addr)
            }
            Peer(
                id = id,
                name = aliases[id] ?: obj.str("name"),
                role = obj.str("role") ?: "Leaf",
                direct = obj.bool("direct"),
                latency = obj.long("latency")?.toInt(),
                networkIps = ips,
                speedTestNetworks = emptyList(),
            )
        }
        val primary = profilesMap.values.firstOrNull { it.interfaceReady } ?: profilesMap.values.firstOrNull()
        return (primary ?: ConnectionState()).copy(
            nodeId = nodeId,
            interfaceReady = json.bool("hasInterface"),
            online = online,
            selectionGeneration = selectionGeneration,
            addresses = profilesMap.values.flatMap(ConnectionState::addresses),
            peersObserved = json.bool("peersObserved"),
            peers = peersList,
            selectedProfiles = profilesMap.keys,
            profiles = profilesMap,
        )
    }

    private fun applyAliases(state: ConnectionState, aliases: Map<String, String>): ConnectionState =
        state.copy(peers = state.peers.map { peer -> peer.copy(name = aliases[peer.id] ?: peer.name) })

    private fun preferenceIssueCode(issue: org.rusttier.android.HostedPortPreferenceStore.Issue): String = when (issue) {
        org.rusttier.android.HostedPortPreferenceStore.Issue.Corrupt -> "preference_corrupt"
        org.rusttier.android.HostedPortPreferenceStore.Issue.Unavailable -> "preference_unavailable"
        org.rusttier.android.HostedPortPreferenceStore.Issue.RevisionExhausted -> "preference_revision_exhausted"
    }

    private fun mapProbeOutcome(reason: HostedMoonFailure): String = when (reason) {
        HostedMoonFailure.Timeout -> "timed-out"
        HostedMoonFailure.DnsFailed -> "dns-failed"
        HostedMoonFailure.Denied -> "refused"
        HostedMoonFailure.Unconfirmed, HostedMoonFailure.QualificationUnconfirmed -> "unverified"
        else -> "unavailable"
    }

    private fun mapSpeedFailure(reason: HostedMoonFailure): String = when (reason) {
        HostedMoonFailure.Denied -> "unauthorized"
        HostedMoonFailure.Timeout -> "timeout"
        HostedMoonFailure.Cancelled -> "cancelled"
        HostedMoonFailure.Busy -> "busy"
        HostedMoonFailure.MeasurementUnconfirmed, HostedMoonFailure.Unconfirmed,
        HostedMoonFailure.QualificationUnconfirmed -> "measurement-unconfirmed"
        HostedMoonFailure.TargetChanged, HostedMoonFailure.Retired -> "network-changed"
        else -> "unavailable"
    }

    private fun JsonObject.str(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

    private fun JsonObject.bool(key: String): Boolean =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

    private fun JsonObject.long(key: String): Long? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
}
