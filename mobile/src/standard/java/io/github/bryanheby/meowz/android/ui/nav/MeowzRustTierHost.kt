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
import io.github.bryanheby.meowz.android.bg.hostedMoonDurationMs
import io.github.bryanheby.meowz.android.boot.StartOnBoot
import io.github.bryanheby.meowz.android.core.BuildConfig
import io.github.bryanheby.meowz.android.preference.MeowzRustTierPortSettings
import io.github.bryanheby.meowz.android.preference.forgetNetwork
import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import io.github.bryanheby.meowz.android.repo.migrateLegacyRustTierRules
import io.github.bryanheby.meowz.android.vpn.VpnStateRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortForwardingControl
import org.rusttier.android.RustTierHostedSession
import org.rusttier.android.perapp.PerAppPolicy
import org.rusttier.android.perapp.PolicyRead
import org.rusttier.android.sdkui.HostedPortForwardingHostAdapter
import org.rusttier.android.sdkui.HostedPortForwardingRuntimeBridge
import org.rusttier.android.sdkui.HostedPortForwardingRuntimeSnapshot
import org.rusttier.android.sdkui.HostedPortRuntimeOwner
import org.rusttier.android.sdkui.HostedStartOnBootHostAdapter
import org.rusttier.android.ui.ConnectionState
import org.rusttier.android.ui.LocalMoonStore
import org.rusttier.android.ui.LocalPeerNameStore
import org.rusttier.android.ui.LocalProfileStore
import org.rusttier.android.ui.MoonEditFailure
import org.rusttier.android.ui.MoonEndpointRow
import org.rusttier.android.ui.MoonEntry
import org.rusttier.android.ui.MoonProbeState
import org.rusttier.android.ui.MoonSpeedPath
import org.rusttier.android.ui.Peer
import org.rusttier.android.ui.PeerIp
import org.rusttier.android.ui.PeerNameSettings
import org.rusttier.android.ui.PeerObservation
import org.rusttier.android.ui.PeerObservationStatus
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

// No state field on legacy snapshots. Let the SDK interpret peersObserved in that case.
internal fun hostedPeerObservation(state: String?, readAt: Long?, observed: Boolean, empty: Boolean): PeerObservation? {
    val status = when {
        state == null -> return null
        state == "loading" -> PeerObservationStatus.Loading
        state == "empty" && observed && empty -> PeerObservationStatus.Empty
        state == "observed" && observed && !empty -> PeerObservationStatus.Observed
        else -> PeerObservationStatus.Failed
    }
    return PeerObservation(
        status,
        updatedAtMillis = readAt?.takeIf { status == PeerObservationStatus.Empty || status == PeerObservationStatus.Observed },
        supportsIpRequest = false,
        supportsSpeedTest = false,
    )
}

@Composable
internal fun ObserveMeowzRustTier(host: MeowzRustTierHost) {
    if (!BuildConfig.RUSTTIER_HOSTED) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, host) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            host.vpn.state.collectLatest { status ->
                if (status != io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) {
                    host.onDisconnected()
                    return@collectLatest
                }
                // Leaving STARTED stops observation, not the service-owned measurement.
                while (isActive) {
                    host.readCurrentSnapshot()
                    delay(if (host.shouldFastPoll()) 250L else 1_000L)
                }
            }
        }
    }
}

/** Only product-defined error labels may leave the IPC failure boundary. */
internal fun safeHostedRouteFailureCode(code: String): String = when (code) {
    "android_installation_missing", "android_vpn_permission", "binding_unconfirmed",
    "backend_error", "disconnect_before_network_change", "invalid_profile", "invalid_request",
    "invalid_selection", "missing_owner", "native_installation_rejected", "native_route_ack_rejected",
    "physical_changed", "physical_lan_conflict", "physical_unavailable", "preference_changed",
    "profile_changed", "proxy_preflight_failed", "proxy_reader_stopped", "reader_unavailable",
    "recovery_failed", "retirement_unconfirmed", "review_expired", "route_install_failed",
    "rt_start_failed", "rusttier_address_lan_conflict", "rusttier_app_rules_empty",
    "rusttier_app_rules_invalid", "rusttier_app_rules_need_direct", "select_profile",
    "select_signed_address", "stale_owner", "transport_overlap", "tun_preflight_failed",
    "vpn_app_capture_unavailable", "vpn_proxy_app_rules_empty", "vpn_proxy_app_rules_invalid" -> code
    else -> "unknown_route_failure"
}

internal class HostedRouteFailureState {
    private val code = AtomicReference<String?>(null)

    fun remember(raw: String, mode: HostedVpnModeState? = null): String {
        val safe = safeHostedRouteFailureCode(raw)
        val detail = mode?.let {
            "$safe; proxy=${if (it.desiredProxy) 1 else 0}/${if (it.actualProxy) 1 else 0}" +
                "; rt=${if (it.desiredRustTier) 1 else 0}/${if (it.actualRustTier) 1 else 0}"
        } ?: safe
        code.set(detail)
        return detail
    }
    fun clear() = code.set(null)

    fun decorateOffline(state: ConnectionState, format: (String) -> String): ConnectionState {
        val failure = code.get() ?: return state
        return if (state.selectedProfiles.isEmpty()) state.copy(error = format(failure)) else state
    }
}

internal fun hostedPerAppRulesSupported(apiLevel: Int): Boolean = apiLevel >= 33

internal class MeowzRustTierPerAppHost(
    private val appContext: Context,
    private val hostedMode: StateFlow<HostedVpnModeState?>,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RustTierPerAppHost {
    private val supported = hostedPerAppRulesSupported(Build.VERSION.SDK_INT)
    private val summaries = Summaries(supported)
    override val summaryFlow: StateFlow<PerAppRuntimeSummary> = summaries.flow
    override val pruneUninstalledOnOpen: Boolean = false
    override val showIncludeRootOption: Boolean = false

    // Include the file operation in the critical section. A slow refresh must
    // never publish an earlier policy after a completed save or reset.
    internal class Summaries(supported: Boolean) {
        private val updates = Mutex()
        private val state = MutableStateFlow(PerAppRuntimeSummary(supported = supported))
        val flow = state.asStateFlow()

        suspend fun update(change: suspend (PerAppRuntimeSummary) -> PerAppRuntimeSummary): PerAppRuntimeSummary =
            updates.withLock { change(state.value).also { state.value = it } }
    }

    init {
        scope.launch {
            refresh()
            hostedMode.collect {
                summaries.update { summary ->
                    if (summary.loadFailed) summary else buildSummary(summary.policy, hostedMode.value, supported)
                }
            }
        }
    }

    suspend fun refresh() {
        loadSummary()
    }

    override suspend fun loadSummary(): PerAppRuntimeSummary = withContext(ioDispatcher) {
        summaries.update { readSummary(it) }
    }

    private fun readSummary(previous: PerAppRuntimeSummary): PerAppRuntimeSummary {
        val read = try {
            migrateLegacyRustTierRules(appContext).read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            PolicyRead.Unavailable
        }
        val error = when (read) {
            PolicyRead.Corrupt -> appContext.getString(org.rusttier.android.ui.R.string.rusttier_perapp_corrupt)
            PolicyRead.Unavailable -> appContext.getString(org.rusttier.android.ui.R.string.rusttier_perapp_unavailable)
            else -> null
        }
        return summaryAfterRead(previous, read, hostedMode.value, error)
    }

    override suspend fun resetCorruptPolicy() {
        // The SDK picker requests this only after the user confirms the reset.
        withContext(ioDispatcher) {
            summaries.update { previous ->
                migrateLegacyRustTierRules(appContext).resetCorruptPolicy()
                readSummary(previous)
            }
        }
    }

    override suspend fun savePolicy(policy: PerAppPolicy): Result<PerAppRuntimeSummary> =
        withContext(ioDispatcher) {
            try {
                Result.success(summaries.update {
                    val canonical = policy.normalized()
                    migrateLegacyRustTierRules(appContext).save(canonical)
                    buildSummary(canonical, hostedMode.value, supported)
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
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

    companion object {
        fun summaryAfterRead(
            previous: PerAppRuntimeSummary,
            read: PolicyRead,
            hosted: HostedVpnModeState?,
            error: String?,
        ): PerAppRuntimeSummary = when (read) {
            PolicyRead.Missing, is PolicyRead.Valid -> buildSummary(read.requirePolicy(), hosted, previous.supported)
            PolicyRead.Corrupt, PolicyRead.Unavailable -> previous.copy(
                loadFailed = true,
                canReset = read == PolicyRead.Corrupt,
                enforced = false,
                appliedToCurrentSession = null,
                lastError = error,
            )
        }

        private fun buildSummary(
            policy: PerAppPolicy,
            hosted: HostedVpnModeState?,
            supported: Boolean,
        ): PerAppRuntimeSummary {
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
        supportsPeerSpeedTest = false,
        supportsMoonSpeedTest = true,
        supportsMoonFileImport = BuildConfig.RUSTTIER_HOSTED &&
            Build.VERSION.SDK_INT >= 33 && RustTierHostedSession.supportsMoonFileImport,
        supportsPeerIpRequest = false,
        supportsOidcSignIn = false,
        showAppearanceSetting = false,
        requiresVpnConsent = true,
        requiresNotificationPermissionPrompt = true,
        captureSpeedSequence = false,
        copyStyle = RustTierCopyStyle.Hosted,
    )

    override val peerNames: StateFlow<PeerNameSettings> = peerNameStore.view

    private val moonStore: LocalMoonStore = LocalMoonStore(
        context = appContext,
        onRefreshPeers = ::enqueuePeerRefresh,
        onAddMoon = { editsJson, world, _, _, _ -> enqueueUpdateMoons(editsJson, world) },
        onRemoveMoon = { editsJson, world -> enqueueUpdateMoons(editsJson, world) },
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
        hostedMode = vpn.hostedMode,
        scope = scope,
    )
    override val perApp: RustTierPerAppHost = perAppHost

    private val portOwner = MutableStateFlow<HostedPortRuntimeOwner?>(null)
    private val portRuntimeState = MutableStateFlow(
        HostedPortForwardingRuntimeSnapshot(supported = Build.VERSION.SDK_INT >= 33),
    )

    private val portBridge = object : HostedPortForwardingRuntimeBridge {
        override val currentOwner: StateFlow<HostedPortRuntimeOwner?> = portOwner.asStateFlow()
        override val runtimeState: StateFlow<HostedPortForwardingRuntimeSnapshot> = portRuntimeState.asStateFlow()

        override suspend fun enablePersistent(
            configurationGeneration: Long,
            entrance: String?,
            expectedPreferenceRevision: Long,
        ): String? {
            // Capture before dispatch to IO. A newly selected network must not
            // inherit an enable command already queued by the previous page.
            val receipt = latestReceipt.get() ?: return "stale_owner"
            val port = receipt.servicePorts ?: return "stale_owner"
            val installation = port.installation ?: return "stale_owner"
            if (port.runtime != currentOwner.value || port.preferenceRevision != expectedPreferenceRevision ||
                port.runtime.runtimeInstance != vpn.lifecycle.value.runId
            ) return "stale_owner"
            val args = JSONObject()
                .put("runtimeInstance", port.runtime.runtimeInstance)
                .put("listenerGeneration", port.runtime.installationGeneration)
                .put("preferenceRevision", expectedPreferenceRevision)
                .put("installation", installation)
                .put("configuration", configurationGeneration)
            if (entrance != null) args.put("entrance", entrance)
            val reply = withContext(Dispatchers.IO) {
                vpn.runRustTierTrialUiCommand(
                    receipt.owner.attachment,
                    receipt.owner.selectionGeneration,
                    receipt.owner.physicalEpoch,
                    JSONObject().put("op", "enableHostedPortPreference").put("args", args).toString(),
                )
            } ?: return "stale_owner"
            return runCatching {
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
                // Binder disappeared. Only the SDK may change the stored intent.
                // A durable Off does not confirm withdrawal in the VPN process.
                HostedPortForwardingControl.disablePersistent(preferenceStore, expectedPreferenceRevision)
                    ?: "request_pending"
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
        val session: HostedManagementSession,
        val op: HostedUiOperation,
        val args: JsonElement,
        val peerRefreshId: String? = null,
        val editToken: String? = null,
    )

    private data class ActiveMoonCall(
        val request: HostedMoonRequest,
        val owner: RustTierTrialUiOwnerKey,
        val job: Job,
        val isSpeedTest: Boolean,
        val speedTarget: String? = null,
        val dispatched: AtomicReference<HostedMoonRequest?>,
    )

    private val latestReceipt = AtomicReference<RustTierTrialUiReceipt?>(null)
    private val foreground = AtomicBoolean(false)
    private val peerPageVisible = AtomicBoolean(false)
    private data class PendingJoin(val target: String, val reviewId: String)
    private val pendingJoin = AtomicReference<PendingJoin?>(null)
    private val lastCommandAt = AtomicReference(0L)
    private val commands = Channel<QueuedCommand>(32)
    // Main thread only. Unsent offline edits remain in the SDK store and
    // acquire neither an owner nor a deadline until management is available.
    private val scheduledEdits = mutableSetOf<String>()
    private var offlineEdits = true
    private val moonCalls = HostedMoonCallSlot<ActiveMoonCall>()
    private var cursor: RustTierTrialUiEventCursor? = null
    @Volatile private var management: HostedManagementSession? = null
    private var lastConfirmedInstallation: Long? = null
    private var lastReportedFailureKey: String? = null
    private val lastRouteFailure = HostedRouteFailureState()
    private var lastProgressSequence = 0L
    private var switchJob: Job? = null

    private suspend fun runCommand(command: QueuedCommand): RustTierTrialCommandResult {
        val owner = command.session.owner
        val encoded = RustTierTrialUiCommandWire.encode(command.op, command.args, command.session.installation)
            ?: return RustTierTrialCommandResult.Failure("invalid_request")
        return try {
            RustTierTrialUiCommandWire.decode(
                vpn.runRustTierTrialUiCommand(owner.attachment, owner.selectionGeneration, owner.physicalEpoch, encoded),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RustTierTrialCommandResult.Failure("backend_error")
        }
    }

    private fun acceptMoonList(payload: JsonObject?): Boolean {
        val entries = payload?.get("entries") as? JsonArray ?: return false
        return try {
            // An ordinary list can refresh the UI, never confirm a write. The
            // SDK return value reports confirmed edits, not successful reads.
            moonStore.receive(buildJsonObject {
                put("entries", entries)
                put("results", JsonObject(emptyMap()))
            }.toString())
            true
        } catch (_: org.json.JSONException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun isCurrent(session: HostedManagementSession): Boolean {
        val binding = vpn.lifecycle.value
        return management === session && session.isBoundTo(binding.binding, binding.runId) &&
            session.installation != null && vpn.hostedMode.value?.installationSequence == session.installation
    }

    private fun finishCommand(command: QueuedCommand, result: RustTierTrialCommandResult) {
        if (management !== command.session) return // A replacement owns its own spinner and edit queue.
        val id = command.peerRefreshId
        if (!isCurrent(command.session)) {
            if (id != null) command.session.finishRefresh(id)
            command.editToken?.let {
                scheduledEdits.remove(it)
                moonStore.rejectEdit(it, MoonEditFailure.Revoked)
            }
            return
        }
        if (id != null && !command.session.awaiting(id)) return
        val payload = (result as? RustTierTrialCommandResult.Success)?.value as? JsonObject
        when (command.op) {
            HostedUiOperation.RefreshPeers -> {
                if (id == null) return
                val outcome = command.session.completePeerRefresh(id, result) ?: return
                if (outcome != HostedPeerRefreshResult.Success) {
                    _uiMessages.tryEmit(appContext.getString(R.string.rt_peers_refresh_failed))
                }
            }
            HostedUiOperation.ViewMoons -> acceptMoonList(payload)
            HostedUiOperation.UpdateMoons -> {
                val token = command.editToken ?: return
                scheduledEdits.remove(token)
                if (moonStore.isPending(token)) {
                    HostedMoonEditWire.deliver(token, result, moonStore::confirmEdit, moonStore::rejectEdit)
                }
            }
            HostedUiOperation.ObservePeers -> Unit
        }
    }

    init {
        scope.launch(Dispatchers.IO) {
            for (command in commands) {
                val token = command.editToken
                val ready = if (token == null) isCurrent(command.session) else withContext(Dispatchers.Main.immediate) {
                    isCurrent(command.session) && token in scheduledEdits && moonStore.markSubmitted(token)
                }
                val result = if (ready && isCurrent(command.session)) runCommand(command)
                else RustTierTrialCommandResult.Failure("stale_owner")
                withContext(Dispatchers.Main.immediate) { finishCommand(command, result) }
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            // This collector survives rotation and still retires commands on a real disconnect.
            vpn.state.collect { state ->
                if (state != io.github.bryanheby.meowz.android.vpn.ServiceState.Connected) onDisconnected()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            peerNameStore.view.collect { settings ->
                _connection.value = applyAliases(_connection.value, settings.peerAliases)
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            vpn.hostedMode.collect { hosted ->
                if (hosted == null) return@collect
                if (hosted.actualRustTier) lastRouteFailure.clear()
                val failureCode = hosted.reviewFailure ?: hosted.rustTierFailure
                if (failureCode != null && !hosted.actualRustTier) {
                    val key = "${hosted.generation}:$failureCode"
                    if (key != lastReportedFailureKey) {
                        lastReportedFailureKey = key
                        val pending = pendingJoin.get()
                        if (pending != null && (hosted.reviewId != pending.reviewId ||
                            !pendingJoin.compareAndSet(pending, null))) return@collect
                        if (failureCode != "superseded") {
                            val safeCode = lastRouteFailure.remember(failureCode, hosted)
                            _uiMessages.tryEmit(appContext.getString(R.string.rt_hosted_connect_failed, safeCode))
                        }
                        _connection.value = offlineConnection()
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
        val leaving = shouldObservePeers() && !(visible && observePeers)
        foreground.set(visible)
        peerPageVisible.set(observePeers)
        if (leaving) {
            management?.abandonRefresh()
            moonCalls.active?.takeUnless { it.isSpeedTest }?.let { cancelActiveMoonCall(it, user = false) }
            moonStore.clearProbes()
        }
    }

    fun onTabOpened() {
        scope.launch {
            startOnBootHost.refresh()
            perAppHost.refresh()
            portForwardingAdapter.loadSummary()
        }
    }

    internal suspend fun readCurrentSnapshot() {
        val binding = vpn.lifecycle.value
        val revision = withContext(Dispatchers.IO) { preferenceStore.load().takeIf { it.issue == null }?.revision }
        val raw = vpn.rustTierTrialUiSnapshot(shouldObservePeers())
        val receipt = RustTierTrialUiReceipt.decode(raw, 1L)
        if (binding.binding != vpn.lifecycle.value.binding || binding.runId != vpn.lifecycle.value.runId) {
            onDisconnected()
            return
        }
        if (receipt == null) {
            onDisconnected()
            return
        }
        val installation = receipt.installationSequence
        val changed = management?.matches(receipt.owner, installation, receipt.reviewNetwork,
            binding.binding, binding.runId) != true
        latestReceipt.set(receipt)
        if (changed) {
            moonStore.clearProbes()
            retireMoonEdits()
            management = HostedManagementSession(receipt.owner, installation, receipt.reviewNetwork,
                binding.binding, binding.runId)
            cursor = RustTierTrialUiEventCursor(receipt.owner)
            moonCalls.active?.let { cancelActiveMoonCall(it, user = false) }
            if (HostedUiOperation.ViewMoons in receipt.support) {
                enqueue(receipt.owner, HostedUiOperation.ViewMoons, JsonObject(emptyMap()))
            }
        }

        if (offlineEdits && HostedUiOperation.UpdateMoons in receipt.support && management?.let(::isCurrent) == true) {
            offlineEdits = false
            enqueueUpdateMoons(moonStore.pendingJson())
        }

        val eventCursor = cursor
        if (eventCursor != null) {
            for (event in eventCursor.take(receipt)) {
                if (event.kind == "moons") {
                    withContext(Dispatchers.Main.immediate) {
                        acceptMoonList(event.payload)
                    }
                }
            }
        }

        val decoded = HostedConnectionDecoder.decode(receipt.connection, peerNameStore.view.value.peerAliases)
        if (decoded.selectedProfiles.isNotEmpty()) {
            val pending = pendingJoin.get()
            val mode = vpn.hostedMode.value
            if (pending != null && mode?.actualRustTier == true && mode.installationSequence == installation &&
                (mode.reviewId == null || mode.reviewId == pending.reviewId) &&
                receipt.reviewNetwork == pending.target && decoded.profiles[pending.target]?.interfaceReady == true
            ) pendingJoin.compareAndSet(pending, null)
        }
        if (vpn.hostedMode.value?.actualRustTier == true) lastRouteFailure.clear()
        _connection.value = lastRouteFailure.decorateOffline(decoded) {
            appContext.getString(R.string.rt_hosted_connect_failed, it)
        }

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

        val preferences = withContext(Dispatchers.IO) { preferenceStore.load() }
        // The SDK snapshot is evidence, never the authority for the VPN run.
        if (latestReceipt.get() !== receipt) return
        val port = receipt.servicePorts
        if (port != null && binding.binding == vpn.lifecycle.value.binding && binding.runId == vpn.lifecycle.value.runId &&
            port.runtime.runtimeInstance == binding.runId && port.preferenceRevision == revision &&
            preferences.issue == null && preferences.revision == revision &&
            management?.let(::isCurrent) == true && port.installation == installation
        ) {
            updatePortRuntimeSnapshot(receipt, decoded, port)
        } else {
            portOwner.value = null
            portRuntimeState.value = HostedPortForwardingRuntimeSnapshot(supported = Build.VERSION.SDK_INT >= 33)
        }
    }

    internal fun onDisconnected() {
        val hadReceipt = latestReceipt.getAndSet(null) != null
        management = null
        lastConfirmedInstallation = null
        cursor = null
        moonCalls.active?.let { cancelActiveMoonCall(it, user = false) }
        moonStore.clearProbes()
        if (hadReceipt) retireMoonEdits()
        _connection.value = offlineConnection()
        portOwner.value = null
        portRuntimeState.value = HostedPortForwardingRuntimeSnapshot(
            supported = Build.VERSION.SDK_INT >= 33,
        )
    }

    private fun updatePortRuntimeSnapshot(
        receipt: RustTierTrialUiReceipt,
        decoded: ConnectionState,
        portReceipt: HostedPortSettingsReceipt,
    ) {
        val activeNetwork = receipt.reviewNetwork
        val activeAddresses = activeNetwork
            ?.let { decoded.profiles[it]?.addresses }
            .orEmpty()
            .map { it.substringBefore('/') }
            .filter { '.' in it && ':' !in it }
            .distinct()
        portOwner.value = portReceipt.runtime
        portRuntimeState.value = HostedPortForwardingRuntimeSnapshot(
            supported = Build.VERSION.SDK_INT >= 33,
            activeNetworkId = activeNetwork,
            availableEntrances = activeAddresses,
            owner = portReceipt.runtime,
            preferenceRevision = portReceipt.preferenceRevision,
            readback = HostedPortControlReadback(
                portReceipt.state, portReceipt.authorizationGeneration, portReceipt.issue,
                portReceipt.activeListeners, portReceipt.retirementConfirmed,
            ),
            activeConfigurationGeneration = portReceipt.configurationGeneration?.takeIf { it > 0L },
            boundInterfaceName = portReceipt.interfaceName,
            boundEntranceAddress = portReceipt.entrance,
        )
    }

    private fun offlineConnection(): ConnectionState {
        val pending = pendingJoin.get()?.target ?: return lastRouteFailure.decorateOffline(ConnectionState()) {
            appContext.getString(R.string.rt_hosted_connect_failed, it)
        }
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
        lastRouteFailure.clear()
        if (ids.isEmpty()) {
            pendingJoin.set(null)
            if (!VpnService.leaveRustTier(appContext)) {
                _uiMessages.tryEmit(appContext.getString(R.string.home_vpn_stop_refused))
            }
            return
        }
        val targetId = ids.singleOrNull() ?: return
        val reviewId = UUID.randomUUID().toString()
        val pending = PendingJoin(targetId, reviewId)
        pendingJoin.set(pending)
        fun refused(message: Int) {
            if (pendingJoin.compareAndSet(pending, null)) {
                _connection.value = latestReceipt.get()?.let {
                    HostedConnectionDecoder.decode(it.connection, peerNameStore.view.value.peerAliases)
                } ?: ConnectionState()
                _uiMessages.tryEmit(appContext.getString(message))
            }
        }
        switchJob = scope.launch(Dispatchers.Main.immediate) {
            val exited = awaitRustTierSwitch(
                vpn.lifecycle, vpn.hostedMode,
                sameTarget = { latestReceipt.get()?.reviewNetwork == targetId && management?.let(::isCurrent) == true },
                leave = { VpnService.leaveRustTier(appContext) },
            )
            if (!exited) {
                refused(R.string.home_vpn_stop_refused)
                return@launch
            }
            if (pendingJoin.get() !== pending) return@launch
            _connection.value = offlineConnection()
            if (!VpnService.startRustTier(appContext, targetId, reviewId)) {
                refused(R.string.home_start_refused)
            }
        }
    }

    override fun saveProfile(profile: Profile, isActive: Boolean) {
        profileStore.save(profile)
    }

    override suspend fun removeProfile(profile: Profile, isActive: Boolean): Boolean {
        val id = profile.id
        val network = id.toULongOrNull(16)?.takeIf { it != 0UL } ?: return false
        return withContext(Dispatchers.IO) {
            val removed = removeConfirmedProfile(profile, profileStore::find, retire = {
                val recovering = vpn.hostedMode.value?.recoveringRustTierNetwork == id
                val serviceActive = vpn.state.value in setOf(io.github.bryanheby.meowz.android.vpn.ServiceState.Connected, io.github.bryanheby.meowz.android.vpn.ServiceState.Connecting)
                if (serviceActive || isActive || recovering) {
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
                    val boot = bootStore.load()
                    val preferences = preferenceStore.load()
                    preferenceStore.forgetNetwork(network.toLong(), preferences) &&
                        bootStore.forgetNetwork(network.toLong(), boot)
                }
            }, remove = { original ->
                withContext(Dispatchers.Main.immediate) { profileStore.remove(original) }
            })
            if (removed) {
                portForwardingAdapter.loadSummary()
                val bootState = startOnBootHost.refresh()
                if (!bootState.enabled) {
                    runCatching { StartOnBoot.setEnabled(appContext, false, rustTier = true) }
                }
            }
            removed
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

    override fun retryMoonEdit(id: String): Boolean {
        val previous = moonStore.operationId(id) ?: return false
        return moonStore.retry(id, previous)
    }

    override fun removeMoon(id: String) {
        moonStore.remove(id)
    }

    override fun preferMoonEndpoint(id: String, endpoint: MoonEndpointRow?) {
        moonStore.prefer(id, endpoint)
    }

    override fun probeMoon(id: String, endpoint: MoonEndpointRow?): Boolean = moonStore.probe(id, endpoint)

    override fun inspectMoon(bytes: ByteArray): String? =
        if (Build.VERSION.SDK_INT >= 33 && capabilities.supportsMoonFileImport) {
            RustTierHostedSession.inspectMoon(bytes)
        } else null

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
        fun unavailable() {
            _uiMessages.tryEmit(appContext.getString(R.string.rt_moon_unavailable))
        }
        if (moon == null || moonCalls.active != null) return unavailable()
        val receipt = latestReceipt.get() ?: return unavailable()
        val session = management?.takeIf(::isCurrent) ?: return unavailable()
        val authority = receipt.moonDiagnostics?.takeIf { it.network == network } ?: return unavailable()
        val revision = moons.value.firstOrNull {
            it.id == moon.world && !it.queued && moon.endpoint.root == peer && moon.endpoint in it.endpoints()
        }?.revision ?: return unavailable()
        val request = HostedMoonRequest(
            id = UUID.randomUUID().toString(),
            authority = authority,
            target = HostedMoonTarget(moon.world, revision, moon.endpoint.root, moon.endpoint.url),
            action = HostedMoonAction.Both,
            durationMs = hostedMoonDurationMs(seconds) ?: return unavailable(),
        )
        lastProgressSequence = 0L
        _speedTestState.value = PeerSpeedState(target = target, token = request.id, running = true)
        lastCommandAt.set(SystemClock.elapsedRealtime())
        val dispatched = AtomicReference<HostedMoonRequest?>(null)
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val result = try {
                dispatched.set(request)
                ensureActive()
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
                if (!isCurrent(session)) {
                    cancelActiveMoonCall(current, user = false)
                    return@withContext
                }
                val terminal = moonCalls.finish(current, result) ?: return@withContext
                finishSpeedTest(target, request.id, moon.observedAddress, terminal)
            }
        }
        moonCalls.start(ActiveMoonCall(request, receipt.owner, job, isSpeedTest = true, speedTarget = target, dispatched = dispatched))
        job.start()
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
        val session = management?.takeIf(::isCurrent) ?: return false
        val authority = receipt.moonDiagnostics ?: return false
        if (moonCalls.active != null) return false
        val moon = moonStore.view.value.firstOrNull { it.id == id } ?: return false
        val probe = HostedMoonProbeTicket.parse(moon, endpoint, requestJson) ?: return false
        val initialRequest = probe.transport(probe.targets.first(), authority)
        lastCommandAt.set(SystemClock.elapsedRealtime())
        val dispatched = AtomicReference<HostedMoonRequest?>(null)
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val results = mutableListOf<HostedMoonResult?>()
            try {
                for ((index, target) in probe.targets.withIndex()) {
                    val req = if (index == 0) initialRequest else probe.transport(target, authority)
                    dispatched.set(req)
                    ensureActive()
                    val response = vpn.runRustTierTrialUiCommand(
                        receipt.owner.attachment,
                        receipt.owner.selectionGeneration,
                        receipt.owner.physicalEpoch,
                        HostedMoonDiagnosticWire.encode(req, cancel = false),
                    )
                    ensureActive()
                    results.add(HostedMoonDiagnosticWire.decode(req, response))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The incomplete sweep is reported as unavailable, never as a successful partial list.
            }
            withContext(Dispatchers.Main.immediate) {
                val active = moonCalls.active?.takeIf { it.request === initialRequest } ?: return@withContext
                moonCalls.clear(active)
                moonStore.receiveProbe(if (isCurrent(session)) probe.response(results) else probe.response(failure = "target"))
            }
        }
        val call = ActiveMoonCall(initialRequest, receipt.owner, job, isSpeedTest = false, dispatched = dispatched)
        moonCalls.startProbe(call, scope + Dispatchers.Main.immediate) {
            // Clear the slot before the SDK callback, which can start the next world synchronously.
            cancelActiveMoonCall(it, user = false)
            scope.launch(Dispatchers.Main.immediate) {
                moonStore.receiveProbe(probe.timeoutResponse(call.job))
            }
        }
        job.start()
        return true
    }

    private fun cancelActiveMoonCall(call: ActiveMoonCall, user: Boolean) {
        if (!moonCalls.clear(call)) return
        call.job.cancel()
        val current = _speedTestState.value
        if (call.isSpeedTest && current != null && current.token == call.request.id) {
            _speedTestState.value = current.copy(running = false, error = if (user) "cancelled" else "unavailable")
        }
        val pending = call.dispatched.get() ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                vpn.runRustTierTrialUiCommand(
                    call.owner.attachment,
                    call.owner.selectionGeneration,
                    call.owner.physicalEpoch,
                    HostedMoonDiagnosticWire.encode(pending, cancel = true, user = user),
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
        val session = management ?: return false
        if (!session.beginRefresh(requestId)) return false
        return enqueue(
            receipt.owner,
            HostedUiOperation.RefreshPeers,
            buildJsonObject { put("requestId", requestId) },
            peerRefreshId = requestId,
        ).also { if (!it) session.finishRefresh(requestId) }
    }

    private fun retireMoonEdits() {
        val retired = scheduledEdits.toList()
        scheduledEdits.clear()
        retired.forEach { moonStore.rejectEdit(it, MoonEditFailure.Revoked) }
    }

    private fun enqueueUpdateMoons(editsJson: String, world: String? = null) {
        val receipt = latestReceipt.get()
        if (receipt == null || HostedUiOperation.UpdateMoons !in receipt.support || management?.let(::isCurrent) != true) {
            offlineEdits = true
            return
        }
        // One edit and matched readback per command. SDK pendingJson includes
        // in-flight items, so a retry must never re-dispatch an unrelated item.
        for (edit in HostedMoonEditWire.pending(editsJson, world)) {
            val token = moonStore.operationId(edit.world) ?: continue
            if (edit.token != token || !moonStore.isPending(token) || !scheduledEdits.add(token)) continue
            if (!enqueue(receipt.owner, HostedUiOperation.UpdateMoons, edit.args, editToken = token)) {
                scheduledEdits.remove(token)
                moonStore.rejectEdit(token, MoonEditFailure.Busy)
            }
        }
    }

    private fun enqueue(
        owner: RustTierTrialUiOwnerKey,
        op: HostedUiOperation,
        args: JsonElement,
        peerRefreshId: String? = null,
        editToken: String? = null,
    ): Boolean {
        val session = management?.takeIf { it.owner == owner && isCurrent(it) } ?: return false
        val ok = commands.trySend(QueuedCommand(session, op, args, peerRefreshId, editToken)).isSuccess
        if (ok) lastCommandAt.set(SystemClock.elapsedRealtime())
        return ok
    }

    private fun applyAliases(state: ConnectionState, aliases: Map<String, String>): ConnectionState =
        state.copy(peers = state.peers.map { peer -> peer.copy(name = aliases[peer.id] ?: peer.name) })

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
}

internal object HostedConnectionDecoder {
    fun decode(json: JsonObject, aliases: Map<String, String>): ConnectionState {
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
        // :vpn filters claims at read time. Never carry addresses across profiles
        // or infer a speed-test/IP-query capability from a passive observation.
        val installedNetwork = profilesMap.entries.singleOrNull()?.takeIf {
            profilesArray.size == 1 && json.bool("hasInterface") && it.value.interfaceReady && it.value.status == "OK"
        }?.key
        val peersList = peersArray.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val ips = (obj["networkIps"] as? JsonArray).orEmpty().mapNotNull ip@{ ipEntry ->
                val ipObj = ipEntry as? JsonObject ?: return@ip null
                val netId = ipObj.str("networkId")?.takeIf { it == installedNetwork } ?: return@ip null
                val addr = ipObj.str("address") ?: return@ip null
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
            peerObservation = hostedPeerObservation(
                json.str("hostedPeerState"), json.long("hostedPeersReadAt"), json.bool("peersObserved"), peersList.isEmpty(),
            ),
            peers = peersList,
            selectedProfiles = profilesMap.keys,
            profiles = profilesMap,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

    private fun JsonObject.bool(key: String): Boolean =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

    private fun JsonObject.long(key: String): Long? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
}
