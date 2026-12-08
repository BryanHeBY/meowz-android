package io.github.bryanheby.meowz.android.ui.screens.proxies

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.api.AdaptiveGroupStatus
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
import io.github.bryanheby.meowz.android.api.ControllerAccess
import io.github.bryanheby.meowz.android.api.ControllerSnapshot
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.GroupDelayTester
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import io.github.bryanheby.meowz.android.api.ProxiesResult
import io.github.bryanheby.meowz.android.api.RouteMode
import io.github.bryanheby.meowz.android.api.controllerStatus
import io.github.bryanheby.meowz.android.bg.BaseService
import io.github.bryanheby.meowz.android.diagnostics.FaultDiagnostics
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.diagnostics.FaultProcess
import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.ui.screens.providers.adaptiveGroupNamesFromYaml
import io.github.bryanheby.meowz.android.ui.screens.providers.proxyDialersFromYaml
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
    val adaptive: AdaptiveGroupStatus? = null,
    val adaptiveConfigured: Boolean = false,
    val selectable: Boolean = !type.equals("LoadBalance", ignoreCase = true),
)

@Immutable
data class ProxyGroupsUiState(
    val state: BaseService.State = BaseService.State.Idle,
    val hasProfile: Boolean = false,
    val groups: List<ProxyGroupUi> = emptyList(),
    val expandedGroup: String? = null,
    val status: ControllerStatus = ControllerStatus.Loading,
    val waitingForProviders: Boolean = false,
)

private data class GroupsRead(val rows: List<ProxyGroupUi>, val pendingProviders: Boolean)

class ProxyGroupsViewModel(
    private val controller: ControllerAccess,
    selectedProfile: Flow<ClashProfile?>,
    private val apiForSession: (ControllerSession) -> MeowzAndroidApi,
    private val onRouteChanged: () -> Unit,
    private val onNodeSelected: (String) -> Unit,
    private val saveSelection: suspend (Long, String, () -> Boolean) -> Unit,
    private val loadProfileYaml: suspend (Long) -> String? = { null },
) : ViewModel() {
    private val reload = MutableStateFlow(0L)
    private val expanded = MutableStateFlow<String?>(null)
    private val groupTests = MutableStateFlow<Map<String, GroupTestProgress>>(emptyMap())
    private var deepJob: Job? = null
    private var deepGroup: String? = null
    private var deepSession: ControllerSession? = null
    private val _deepError = MutableStateFlow(false)
    val deepError: StateFlow<Boolean> = _deepError
    private val _deepCancelling = MutableStateFlow(false)
    val deepCancelling: StateFlow<Boolean> = _deepCancelling
    private val _deepResult = MutableStateFlow<AdaptiveSpeedResult?>(null)
    val deepResult: StateFlow<AdaptiveSpeedResult?> = _deepResult
    private val _deepTesting = MutableStateFlow(false)
    val deepTesting: StateFlow<Boolean> = _deepTesting

    private val testJobs = HashMap<String, Job>()
    private val selection = Mutex()
    private val _selectionFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val selectionFailed = _selectionFailed.asSharedFlow()
    private val _testFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val testFailed = _testFailed.asSharedFlow()

    private val snapshot = controller.observe(reload, GroupsRead::pendingProviders, ::recordLoadFailure) { session ->
        val api = apiForSession(session)
        val mode = api.configs().routeMode
        val proxies = api.proxies()
        val pending = api.proxyProviders().any { it.awaitingFirstUpdate }
        val yaml = loadActiveProfile(session)
        val dialers = yaml?.let(::proxyDialersFromYaml).orEmpty()
        val adaptiveNames = yaml?.let(::adaptiveGroupNamesFromYaml).orEmpty()
        controller.requireCurrent(session)
        val rows = proxies.rows(mode, dialers, adaptiveNames)
        val expandedName = expanded.value
        val active = rows.firstOrNull { it.name == expandedName && !it.selectable }
        val adaptive = active?.let {
            try {
                api.adaptiveStatus(it.name)
            } catch (e: MeowzAndroidApiException) {
                Timber.w(e, "loading adaptive group status failed")
                null
            }
        }
        controller.requireCurrent(session)
        GroupsRead(rows.map { if (it.name == active?.name) it.copy(adaptive = adaptive) else it }, pending)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ControllerSnapshot())

    val uiState: StateFlow<ProxyGroupsUiState> = combine(
        controller.lifecycle, selectedProfile, snapshot, groupTests, expanded,
    ) { vpn, profile, data, tests, expandedGroup ->
        val current = data.takeIf { it.session != null && it.session == vpn.session }
        ProxyGroupsUiState(
            state = vpn.state,
            hasProfile = profile != null,
            groups = current?.value?.rows.orEmpty().withTests(tests),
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
                expanded.value = null
            }
        }
    }

    fun stopTests() {
        val jobs = testJobs.values.toList()
        testJobs.clear()
        jobs.forEach { it.cancel() }
        groupTests.value = emptyMap()
        deepJob?.cancel()
        deepJob = null
        deepGroup = null
        deepSession = null
        // Do not start another test while a group-scoped DELETE is still in flight.
        _deepError.value = false
        _deepResult.value = null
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

    fun onDeepTest(group: String, member: String, url: String, upload: Boolean, apply: Boolean) {
        if (_deepTesting.value || _deepCancelling.value) return
        dismissDeepResult()
        val session = currentGroups()
        val target = snapshot.value.value?.rows?.firstOrNull { it.name == group }
        if (session == null || target?.adaptive?.members?.none { it.name == member } != false) {
            _deepError.value = true
            return
        }
        deepSession = session
        deepGroup = group
        _deepTesting.value = true
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = controller.write(session) {
                    apiForSession(session).adaptiveSpeedTest(group, member, url, upload, apply)
                }
                if (controller.isCurrent(session)) {
                    _deepResult.value = result
                    onRetry()
                }
            } catch (e: MeowzAndroidApiException) {
                if (controller.isCurrent(session) && !_deepCancelling.value) {
                    _deepError.value = true
                }
            } finally {
                if (deepJob === coroutineContext.job) {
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
        if (deepGroup != group || _deepCancelling.value) return
        _deepCancelling.value = true
        viewModelScope.launch {
            try {
                // Separate request: awaiting the running POST here would deadlock cancellation.
                controller.write(session) { apiForSession(session).cancelAdaptiveSpeedTest(group) }
                if (deepSession == session && deepGroup == group && deepJob === job) job.cancel()
            } catch (e: MeowzAndroidApiException) {
                if (controller.isCurrent(session) && deepSession == session && deepGroup == group &&
                    _deepResult.value == null) _deepError.value = true
            } finally {
                _deepCancelling.value = false
            }
        }
    }

    fun dismissDeepResult() {
        _deepResult.value = null
        _deepError.value = false
    }

    fun onTestGroup(group: String) {
        val session = currentGroups() ?: return
        val target = snapshot.value.value?.rows?.firstOrNull { it.name == group } ?: return
        testJobs.remove(group)?.cancel()
        val members = target.nodes.map { it.name }
        groupTests.update { it + (group to GroupTestProgress.start(members)) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            try {
                controller.write(session) {
                    val delayTester = GroupDelayTester(apiForSession(session))
                    delayTester.test(group, target.type, members, target.testUrl).collect { result ->
                        controller.requireCurrent(session)
                        groupTests.update { tests ->
                            val progress = tests[group] ?: return@update tests
                            tests + (group to progress.withResult(result))
                        }
                    }
                }
                onRetry()
            } catch (e: MeowzAndroidApiException) {
                if (controller.isCurrent(session)) {
                    Timber.w(e, "testing proxy group failed")
                    _testFailed.tryEmit(Unit)
                }
            } finally {
                if (testJobs[group] === self) {
                    testJobs.remove(group)
                    groupTests.update { it - group }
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
    adaptiveNames: Set<String>,
): List<ProxyGroupUi> = visibleGroups(mode).map { group ->
    ProxyGroupUi(
        name = group.name,
        type = group.type,
        now = group.now,
        testUrl = group.testUrl,
        adaptiveConfigured = group.type == "LoadBalance" && group.name in adaptiveNames,
        nodes = group.all.map { name ->
            val node = proxies[name]
            val member = groups[name]
            ProxyNodeUi(
                name = name,
                type = node?.type ?: member?.type.orEmpty(),
                delay = NodeDelay.fromHistory(node?.history ?: member?.history.orEmpty()),
                selected = name == group.now,
                dialer = dialers[name].takeIf { node?.providerName == "" },
            )
        }.sortedForGroup(group.type),
    )
}

private fun recordLoadFailure(error: MeowzAndroidApiException) {
    Timber.w(error, "loading proxy groups failed")
    val code = when (error) {
        is MeowzAndroidApiException.Http -> error.code
        is MeowzAndroidApiException.Decode -> 2
        is MeowzAndroidApiException.Unreachable -> 1
    }
    FaultDiagnostics.record(FaultProcess.UI, FaultKind.PROXY_GROUP_REFRESH, code)
}
