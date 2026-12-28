package io.github.bryanheby.meowz.android.ui.screens.perapp

import android.graphics.drawable.Drawable
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.BuildConfig
import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.analytics.Analytics
import io.github.bryanheby.meowz.android.bg.HostedAppCaptureIssue
import io.github.bryanheby.meowz.android.contract.MeowzPerAppStore
import io.github.bryanheby.meowz.android.repo.InstalledApp
import io.github.bryanheby.meowz.android.repo.InstalledAppsRepository
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppListCodec
import io.github.bryanheby.meowz.android.repo.PerAppMode
import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

internal data class AppSelectionInspection(val mode: String, val packages: Set<String>)

@Immutable
data class PerAppUiState(
    val loading: Boolean = true,
    val loadFailed: Boolean = false,
    val mode: PerAppMode = PerAppMode.Proxy,
    val selected: Set<String> = emptySet(),
    val query: String = "",
    val showSystemApps: Boolean = false,
    val apps: List<InstalledApp> = emptyList(),
    val currentPolicyApplied: Boolean = false,
    val retainSavedSelections: Boolean = false,
    val selectedAppIssues: Map<String, HostedAppCaptureIssue> = emptyMap(),
) {
    val editable get() = !loading && !loadFailed

    internal val inspection: AppSelectionInspection
        get() = AppSelectionInspection(
            when {
                selected.isEmpty() -> "all"
                mode == PerAppMode.Proxy -> "allow"
                else -> "exclude"
            },
            selected,
        )

    private val pickerApps: List<InstalledApp>
        get() {
            if (!retainSavedSelections || selected.isEmpty()) return apps
            val enumerated = apps.mapTo(HashSet()) { it.packageName }
            val savedOnly = (selected - enumerated).sorted().map { pkg ->
                InstalledApp(packageName = pkg, label = pkg, isSystem = true)
            }
            return savedOnly + apps
        }

    /** The picker and its bulk actions share the same filtered, ordered list. */
    val visibleApps: List<InstalledApp>
        get() {
            val search = query.trim()
            return pickerApps.filter { app ->
                if (search.isNotEmpty()) {
                    // An explicit search may find a system package even if the
                    // user keeps the unfiltered list focused on ordinary apps.
                    app.label.contains(search, ignoreCase = true) ||
                        app.packageName.contains(search, ignoreCase = true)
                } else {
                    showSystemApps || !app.isSystem || app.hasLauncher || app.packageName in selected
                }
            }.sortedBy { app -> if (app.packageName in selected) 0 else 1 }
        }
}

class PerAppProxyViewModel(
    private val perApp: MeowzPerAppStore,
    private val installedApps: InstalledAppsRepository,
    private val analytics: Analytics,
    hostedMode: StateFlow<HostedVpnModeState?>,
    private val inspectApplicationRules: suspend (String, Set<String>) -> Map<String, HostedAppCaptureIssue>,
) : ViewModel() {

    private val config = MutableStateFlow(PerAppConfig())
    private val inspectHosted = BuildConfig.RUSTTIER_PRIVATE_TRIAL && Build.VERSION.SDK_INT >= 33
    private var savedMeowZ: PerAppConfig? = null
    private val apps = MutableStateFlow<List<InstalledApp>>(emptyList())
    private enum class Load { Loading, Failed, Ready }
    private val loading = MutableStateFlow(Load.Loading)
    private val query = MutableStateFlow("")
    private val showSystem = MutableStateFlow(false)
    private val inspectionRevision = MutableStateFlow(0L)
    private val inspectedRules = MutableStateFlow<Pair<AppSelectionInspection, Map<String, HostedAppCaptureIssue>>?>(null)
    private var saving = false
    private var installedPackages: Set<String>? = null

    /** One-shot outcomes for the route to snackbar. */
    sealed interface PerAppEvent {
        /** The persist threw; the route stays open so the user can retry. */
        data object SaveFailed : PerAppEvent

        /**
         * A clipboard import landed: [applied] packages staged, [skipped]
         * named packages the device does not have installed.
         */
        data class Imported(val applied: Int, val skipped: Int) : PerAppEvent

        /** The clipboard held nothing parseable as an app list. */
        data object ImportInvalid : PerAppEvent
        data class ImportNoMatches(val count: Int) : PerAppEvent
    }

    private val _events = MutableSharedFlow<PerAppEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<PerAppEvent> = _events.asSharedFlow()

    private val iconCache = mutableMapOf<String, Drawable?>()

    private val pane = combine(config, hostedMode) { meowz, live ->
        val selected = meowz.packages
        val mode = when {
            selected.isEmpty() -> "all"
            meowz.mode == PerAppMode.Proxy -> "allow"
            else -> "exclude"
        }
        PerAppUiState(
            mode = meowz.mode,
            selected = selected,
            currentPolicyApplied = live?.proxyAppPolicy == appPolicyFingerprint(mode, selected),
            retainSavedSelections = true,
        )
    }

    private val inspectedPane = combine(pane, inspectedRules) { draft, result ->
        draft.copy(selectedAppIssues = result?.takeIf { it.first == draft.inspection }?.second.orEmpty())
    }

    val uiState: StateFlow<PerAppUiState> = combine(
        inspectedPane,
        apps,
        loading,
        query,
        showSystem,
    ) { current, appList, isLoading, search, system ->
        current.copy(
            loading = isLoading == Load.Loading,
            loadFailed = isLoading == Load.Failed,
            query = search,
            showSystemApps = system,
            apps = appList,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PerAppUiState())

    init {
        if (inspectHosted) viewModelScope.launch {
            combine(pane.map { it.inspection }.distinctUntilChanged(), inspectionRevision) { draft, _ -> draft }
                .collectLatest { draft ->
                    val issues = withContext(Dispatchers.IO) {
                        if (draft.packages.isEmpty()) emptyMap()
                        else inspectApplicationRules(draft.mode, draft.packages)
                    }
                    inspectedRules.value = draft to issues
                }
        }
        loadRules(rebuild = false)
    }

    fun retryLoad() {
        if (loading.value == Load.Failed) loadRules(rebuild = false)
    }

    fun rebuildRules() {
        if (loading.value == Load.Failed) loadRules(rebuild = true)
    }

    private fun loadRules(rebuild: Boolean) {
        loading.value = Load.Loading
        viewModelScope.launch {
            try {
                savedMeowZ = if (rebuild) null else perApp.load()
                config.value = savedMeowZ ?: PerAppConfig()
                apps.value = installedApps.load()
                // The package census is only an input to the clipboard import.
                // Saved selections remain editable even after an app disappears.
                installedPackages = installedApps.installedPackageNames()
                loading.value = Load.Ready
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loading.value = Load.Failed
                Timber.w(e, "per-app init failed")
            }
        }
    }

    fun onResume() { inspectionRevision.value++ }

    fun onQueryChange(value: String) { query.value = value }

    fun onToggleSystemApps() { showSystem.value = !showSystem.value }

    fun onModeChange(mode: PerAppMode) {
        config.value = config.value.copy(mode = mode)
    }

    fun onToggleApp(packageName: String) {
        updateSelection { current -> if (packageName in current) current - packageName else current + packageName }
    }

    internal fun onBulkSelection(action: AppSelectionAction, visible: List<InstalledApp>) {
        updateSelection { updateVisibleSelection(it, visible, action) }
    }

    private fun updateSelection(update: (Set<String>) -> Set<String>) {
        config.value = config.value.copy(packages = update(config.value.packages))
    }

    /** The working selection in the share/import wire format. */
    fun exportText(): String = PerAppListCodec.encode(config.value.mode, config.value.packages)

    /**
     * Stages [text] into the working config — deliberately NOT persisted;
     * the ✓ save remains the commit point, so a bad paste is still
     * reversible. Packages are kept only when PackageManager knows them
     * (exact match, never substring); a pasted mode line replaces the mode,
     * a bare list keeps it.
     */
    fun importText(text: String?) {
        if (loading.value != Load.Ready) return
        val parsed = text?.let(PerAppListCodec::parse)
        if (parsed == null) {
            _events.tryEmit(PerAppEvent.ImportInvalid)
            return
        }
        // Reuse the census loaded with the picker. Applying the selection
        // synchronously ensures an immediate Save sees this import, and a
        // second import or manual edit cannot be overwritten by a late census.
        val applied = PerAppListCodec.matchInstalled(parsed.packages, installedPackages)
        if (applied == null) {
            _events.tryEmit(PerAppEvent.ImportNoMatches(parsed.packages.size))
            return
        }
        config.value = config.value.copy(mode = parsed.mode ?: config.value.mode, packages = applied)
        _events.tryEmit(
            PerAppEvent.Imported(applied.size, parsed.packages.size - applied.size),
        )
    }

    fun save(onSaved: () -> Unit) {
        // Checked synchronously: two taps within a frame would otherwise launch
        // two coroutines, both finishing with onSaved() → double popBackStack.
        if (saving || loading.value != Load.Ready) return
        saving = true
        val meowz = config.value
        viewModelScope.launch {
            try {
                if (meowz != savedMeowZ) {
                    perApp.save(meowz)
                    savedMeowZ = meowz
                }
                // Analytics is telemetry, not part of the persist: by the time
                // it runs the selection is already durable, so a failure here
                // must NOT surface as "save failed". Keep the order persist →
                // analytics → onSaved() so analytics still completes before
                // onSaved() pops the route and the ViewModel is destroyed.
                runCatching { analytics.perAppProxySave(config.value.mode.key) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        Timber.w(it, "per-app save analytics failed")
                    }
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "per-app save failed")
                _events.tryEmit(PerAppEvent.SaveFailed)
            } finally {
                saving = false
            }
        }
    }

    /** Icons are fetched per row and memoised; loading all of them up front is visibly slow. */
    suspend fun icon(packageName: String): Drawable? =
        iconCache.getOrPut(packageName) { installedApps.icon(packageName) }
}
