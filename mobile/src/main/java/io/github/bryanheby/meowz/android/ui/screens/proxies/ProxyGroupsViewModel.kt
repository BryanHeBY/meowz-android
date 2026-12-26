package io.github.bryanheby.meowz.android.ui.screens.proxies

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.api.AdaptiveGroupStatus
import io.github.bryanheby.meowz.android.api.ControllerAccess
import io.github.bryanheby.meowz.android.api.ControllerSnapshot
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.GroupDelayTester
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import io.github.bryanheby.meowz.android.api.ProxiesResult
import io.github.bryanheby.meowz.android.api.RouteMode
import io.github.bryanheby.meowz.android.api.controllerStatus
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.ui.screens.providers.proxyDialersFromYaml
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.vpn.ServiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

@Immutable
data class ProxyNodeUi(
    val name: String,
    val type: String,
    val delay: NodeDelay,
    val selected: Boolean,
    /** The saved inline dialer setting; not evidence of the live route. */
    val dialer: String? = null,
    val udpSupported: Boolean? = null,
)

@Immutable
data class ProxyGroupUi(
    val name: String,
    val type: String,
    val now: String,
    val nodes: List<ProxyNodeUi>,
    /** The group's own health-check URL, which its latency test probes with. */
    val testUrl: String? = null,
    /** Share of members tested while a latency test runs; `null` otherwise. */
    val testProgress: Float? = null,
    val testRetestFailed: Boolean = false,
    val adaptive: AdaptiveGroupStatus? = null,
    val selectable: Boolean = !type.equals("LoadBalance", ignoreCase = true),
)

@Immutable
data class ProxyGroupsUiState(
    val state: ServiceState = ServiceState.Idle,
    val hasProfile: Boolean = false,
    val groups: List<ProxyGroupUi> = emptyList(),
    val expandedGroup: String? = null,
    val status: ControllerStatus = ControllerStatus.Loading,
    val waitingForProviders: Boolean = false,
)

private data class GroupsRead(val rows: List<ProxyGroupUi>, val pendingProviders: Boolean)

private data class GroupTests(
    val session: ControllerSession? = null,
    val byGroup: Map<String, GroupTestProgress> = emptyMap(),
) {
    fun update(group: String, generation: Any, action: (GroupTestProgress) -> GroupTestProgress): GroupTests {
        val progress = byGroup[group]?.takeIf { it.generation === generation } ?: return this
        return copy(byGroup = byGroup + (group to action(progress)))
    }
}

class ProxyGroupsViewModel(
    private val controller: ControllerAccess,
    selectedProfile: Flow<ProfileRecord?>,
    private val apiForSession: (ControllerSession) -> MeowzAndroidApi,
    private val onRouteChanged: () -> Unit,
    private val onNodeSelected: (String) -> Unit,
    private val saveSelection: suspend (Long, String, () -> Boolean) -> Unit,
    private val loadProfileYaml: suspend (Long) -> String? = { null },
    private val recordFault: (FaultKind, Int) -> Unit = { _, _ -> },
) : ViewModel() {
    private val reload = MutableStateFlow(0L)
    private val expanded = MutableStateFlow<String?>(null)
    private val groupTests = MutableStateFlow(GroupTests())
    private var deepJob: Job? = null
    private var deepGroup: String? = null
    private var deepSession: ControllerSession? = null
    private val _deepError = MutableStateFlow(false)
    val deepError: StateFlow<Boolean> = _deepError
    private val _deepCancelling = MutableStateFlow(false)
    val deepCancelling: StateFlow<Boolean> = _deepCancelling
    private val _deepResults = MutableStateFlow<Map<AdaptiveProbeStep, AdaptiveProbeState>>(emptyMap())
    val deepResults: StateFlow<Map<AdaptiveProbeStep, AdaptiveProbeState>> = _deepResults
    private val _deepTesting = MutableStateFlow(false)
    val deepTesting: StateFlow<Boolean> = _deepTesting

    private val testJobs = HashMap<String, Job>()
    private val selection = Mutex()
    private val _selectionFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val selectionFailed = _selectionFailed.asSharedFlow()

    private val snapshot = controller.observe(reload, GroupsRead::pendingProviders, { error ->
        recordLoadFailure(error, recordFault)
    }) { session ->
        val api = apiForSession(session)
        val mode = api.configs().routeMode
        val proxies = api.proxies()
        val pending = api.proxyProviders().any { it.awaitingFirstUpdate }
        val yaml = loadActiveProfile(session)
        val dialers = yaml?.let(::proxyDialersFromYaml).orEmpty()
        controller.requireCurrent(session)
        // The local profile may already be deleted, replaced or rejected. Only the live controller
        // can identify an adaptive load balancer. Look it up before expansion, in bounded parallel.
        val slots = Semaphore(4)
        val rows = coroutineScope {
            proxies.rows(mode, dialers).map { row ->
                async {
                    if (row.selectable) return@async row
                    slots.withPermit {
                        controller.requireCurrent(session)
                        try {
                            row.copy(adaptive = api.adaptiveStatus(row.name))
                        } catch (_: MeowzAndroidApiException) {
                            Timber.w("loading adaptive group status failed")
                            row
                        }
                    }
                }
            }.awaitAll()
        }
        controller.requireCurrent(session)
        GroupsRead(rows, pending)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ControllerSnapshot())

    val uiState: StateFlow<ProxyGroupsUiState> = combine(
        controller.lifecycle, selectedProfile, snapshot, groupTests, expanded,
    ) { vpn, profile, data, tests, expandedGroup ->
        val current = data.takeIf { it.session != null && it.session == vpn.session }
        ProxyGroupsUiState(
            state = vpn.state,
            hasProfile = profile != null,
            groups = current?.value?.rows.orEmpty().withTests(tests.takeIf { it.session == vpn.session }?.byGroup.orEmpty()),
            expandedGroup = expandedGroup,
            status = current?.status ?: vpn.controllerStatus,
            waitingForProviders = current?.waitingForProviders == true,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ProxyGroupsUiState())

    init {
        viewModelScope.launch {
            var previous: ControllerSession? = null
            controller.lifecycle.collect { vpn ->
                if (vpn.session == previous) return@collect
                previous = vpn.session
                stopTests()
                groupTests.value = GroupTests()
                expanded.value = null
            }
        }
    }

    fun stopTests() {
        val jobs = testJobs.values.toList()
        testJobs.clear()
        jobs.forEach { it.cancel() }
        groupTests.update { tests ->
            tests.copy(byGroup = tests.byGroup.mapValues { (_, progress) -> progress.finish() })
        }
        val active = deepGroup
        if (active != null && deepSession?.let(controller::isCurrent) == true) {
            onCancelDeepTest(active)
        } else {
            deepJob?.cancel()
            deepJob = null
            deepGroup = null
            deepSession = null
        }
        _deepError.value = false
        _deepResults.value = emptyMap()
        _deepTesting.value = false
    }

    fun onToggleExpanded(group: String) {
        expanded.value = if (expanded.value == group) null else group
        onRetry()
    }

    fun onRetry() {
        reload.update { it + 1 }
    }

    fun onSelectNode(group: String, node: String) {
        val session = currentGroups() ?: return
        val target = snapshot.value.value?.rows?.firstOrNull { it.name == group } ?: return
        if (!target.selectable || target.nodes.none { it.name == node }) return
        viewModelScope.launch {
            selection.withLock {
                if (!controller.isCurrent(session)) return@withLock
                try {
                    controller.write(session) { apiForSession(session).selectProxy(group, node) }
                    onRouteChanged()
                    onNodeSelected(node)
                    // The database selection can move before the service restarts.
                    session.profileId?.let { profileId ->
                        saveSelection(profileId, node) { controller.isCurrent(session) }
                    }
                } catch (e: MeowzAndroidApiException) {
                    if (!controller.isCurrent(session)) return@withLock
                    Timber.w(e, "selecting proxy failed")
                    _selectionFailed.tryEmit(Unit)
                }
                if (controller.isCurrent(session)) onRetry()
            }
        }
    }

    fun onDeepTest(
        group: String,
        member: String?,
        download: Boolean,
        upload: Boolean,
        apply: Boolean,
        selectedMembers: List<String>? = null,
    ) {
        if (_deepTesting.value || _deepCancelling.value || (!download && !upload)) return
        dismissDeepResult()
        val session = if (member == null) currentGroups() else {
            controller.lifecycle.value.session?.takeIf(controller::isCurrent)
        }
        val target = snapshot.value.takeIf { it.session == session }
            ?.value?.rows?.firstOrNull { it.name == group }
        if (session == null || (member == null && target?.adaptive == null)) {
            _deepError.value = true
            return
        }
        deepSession = session
        deepGroup = group
        _deepTesting.value = true
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            val isCurrent = {
                controller.isCurrent(session) && deepJob === self && !_deepCancelling.value
            }
            try {
                val adaptive = if (member == null && target?.adaptive != null) target.adaptive else {
                    controller.read(session) { apiForSession(session).adaptiveStatus(group) }
                }
                if (!isCurrent()) return@launch
                val current = adaptive?.members?.mapTo(hashSetOf()) { it.name }.orEmpty()
                val requested = when {
                    member != null -> listOf(member)
                    selectedMembers != null -> selectedMembers
                    else -> target?.nodes.orEmpty().map { it.name }
                }
                val members = requested.filter { it in current }
                val plan = adaptiveProbePlan(members, download, upload)
                if (plan.isEmpty()) {
                    _deepError.value = true
                    return@launch
                }
                _deepResults.value = plan.associateWith { AdaptiveProbeState.Waiting }
                val publish: (AdaptiveProbeStep, AdaptiveProbeState) -> Unit = { step, result ->
                    _deepResults.update { it + (step to result) }
                }
                val completed = runAdaptiveProbePlan(plan, isCurrent, publish) { step ->
                    controller.write(session) {
                        apiForSession(session).adaptiveSpeedTest(
                            group, step.member, step.direction.url,
                            upload = step.direction == AdaptiveProbeDirection.Upload,
                            apply = apply,
                        )
                    }
                }
                if (isCurrent() && !completed) _deepResults.update { it.finishPending(AdaptiveProbeState.Skipped) }
                if (isCurrent()) onRetry()
            } catch (e: MeowzAndroidApiException) {
                if (isCurrent()) _deepError.value = true
            } finally {
                if (deepJob === self) {
                    deepJob = null
                    _deepTesting.value = false
                }
            }
        }
        deepJob = job
        job.start()
    }

    fun onCancelDeepTest(group: String) {
        val session = deepSession ?: return
        val job = deepJob ?: return
        if (deepGroup != group || _deepCancelling.value || !controller.isCurrent(session)) return
        _deepCancelling.value = true
        val inFlight = _deepResults.value.values.any { it == AdaptiveProbeState.Running }
        _deepResults.update { results ->
            results.mapValues { (_, state) ->
                when (state) {
                    AdaptiveProbeState.Running -> AdaptiveProbeState.Cancelled
                    AdaptiveProbeState.Waiting -> AdaptiveProbeState.Skipped
                    else -> state
                }
            }
        }
        viewModelScope.launch {
            try {
                if (inFlight) {
                    try {
                        controller.write(session) {
                            apiForSession(session).cancelAdaptiveSpeedTest(group)
                        }
                    } catch (e: MeowzAndroidApiException.Http) {
                        if (e.code != 404) throw e
                    }
                    // DELETE signals the test. The POST's terminal answer fences the slot release.
                    job.join()
                } else {
                    job.cancel()
                }
            } catch (e: MeowzAndroidApiException) {
                // A completion racing the DELETE leaves no active test to stop.
                if (e !is MeowzAndroidApiException.Http || e.code != 404) {
                    if (controller.isCurrent(session) && deepSession == session && deepGroup == group) {
                        _deepError.value = true
                    }
                }
            } finally {
                if (deepJob === job) job.cancel()
                _deepCancelling.value = false
                if (controller.isCurrent(session)) onRetry()
            }
        }
    }

    fun dismissDeepResult() {
        _deepResults.value = emptyMap()
        _deepError.value = false
    }

    fun onTestGroup(group: String) {
        val session = currentGroups() ?: return
        val target = snapshot.value.value?.rows?.firstOrNull { it.name == group } ?: return
        val members = target.nodes.map { it.name }
        if (members.isEmpty()) return
        testJobs.remove(group)?.cancel()
        val batch = GroupTestProgress.start(members)
        groupTests.update { tests ->
            val current = tests.takeIf { it.session == session }?.byGroup.orEmpty()
            GroupTests(session, current + (group to batch))
        }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            try {
                controller.write(session) {
                    GroupDelayTester(apiForSession(session)).events(group, target.type, members, target.testUrl)
                        .collect { event ->
                            controller.requireCurrent(session)
                            if (testJobs[group] !== self) return@collect
                            groupTests.update { tests ->
                                tests.update(group, batch.generation) { it.withEvent(event) }
                            }
                        }
                }
                if (testJobs[group] === self && controller.isCurrent(session)) {
                    onRetry()
                }
            } finally {
                if (testJobs[group] === self) {
                    testJobs.remove(group)
                    groupTests.update { it.update(group, batch.generation, GroupTestProgress::finish) }
                }
            }
        }
        testJobs[group] = job
        job.start()
    }

    // Editor selection may point to a different profile while this session is running.
    private suspend fun loadActiveProfile(session: ControllerSession): String? = try {
        session.profileId?.let { loadProfileYaml(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "loading proxy group metadata failed")
        null
    }

    private fun currentGroups(): ControllerSession? = snapshot.value.let { data ->
        data.session?.takeIf { controller.isCurrent(it) && data.value != null }
    }
}

private fun ProxiesResult.rows(
    mode: RouteMode?,
    dialers: Map<String, String>,
): List<ProxyGroupUi> = visibleGroups(mode).map { group ->
    ProxyGroupUi(
        name = group.name,
        type = group.type,
        now = group.now,
        testUrl = group.testUrl,
        nodes = group.all.map { name ->
            val node = proxies[name]
            val member = groups[name]
            ProxyNodeUi(
                name = name,
                type = node?.type ?: member?.type.orEmpty(),
                delay = NodeDelay.fromHistory(node?.history ?: member?.history.orEmpty()),
                selected = name == group.now,
                dialer = dialers[name].takeIf { node?.providerName == "" },
                udpSupported = node?.udpSupported,
            )
        }.sortedForGroup(group.type),
    )
}

private fun recordLoadFailure(error: MeowzAndroidApiException, recordFault: (FaultKind, Int) -> Unit) {
    Timber.w(error, "loading proxy groups failed")
    val code = when (error) {
        is MeowzAndroidApiException.Http -> error.code
        is MeowzAndroidApiException.Decode -> 2
        is MeowzAndroidApiException.Unreachable -> 1
    }
    runCatching { recordFault(FaultKind.PROXY_GROUP_REFRESH, code) }
        .onFailure { Timber.w(it, "recording proxy group refresh failure failed") }
}
