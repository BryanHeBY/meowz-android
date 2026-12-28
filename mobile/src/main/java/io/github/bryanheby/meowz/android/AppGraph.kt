package io.github.bryanheby.meowz.android

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.toRoute
import io.github.bryanheby.meowz.android.analytics.Analytics
import io.github.bryanheby.meowz.android.api.ControllerAccess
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
import io.github.bryanheby.meowz.android.contract.StartOnBootController
import io.github.bryanheby.meowz.android.net.ExitIpLookup
import io.github.bryanheby.meowz.android.net.ProxyProber
import io.github.bryanheby.meowz.android.preference.DnsPreference
import io.github.bryanheby.meowz.android.preference.CaptivePortalPreference
import io.github.bryanheby.meowz.android.preference.CaptivePortalStore
import io.github.bryanheby.meowz.android.preference.ExitIpPreference
import io.github.bryanheby.meowz.android.preference.ThemeModePreference
import io.github.bryanheby.meowz.android.repo.InstalledAppsRepository
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.ui.FlavorUiHooks
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.screens.connections.AppLabels
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionDetailViewModel
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionsViewModel
import io.github.bryanheby.meowz.android.ui.screens.connections.RecentConnectionsStore
import io.github.bryanheby.meowz.android.ui.screens.connections.connectionsPolling
import io.github.bryanheby.meowz.android.ui.screens.dns.DnsViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.ExitIpViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.HomeViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.RouteChanges
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookKinds
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookViewModel
import io.github.bryanheby.meowz.android.ui.screens.logs.LogsViewModel
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.ConfigurationOverrideViewModel
import io.github.bryanheby.meowz.android.ui.screens.perapp.PerAppProxyViewModel
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyEditViewModel
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyServersViewModel
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyDetailViewModel
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyGroupsViewModel
import io.github.bryanheby.meowz.android.ui.screens.rules.RulesViewModel
import io.github.bryanheby.meowz.android.ui.screens.settings.SettingsViewModel
import io.github.bryanheby.meowz.android.ui.screens.statistics.StatisticsViewModel
import io.github.bryanheby.meowz.android.ui.screens.subscribe.RuleSetUpdater
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscribeViewModel
import io.github.bryanheby.meowz.android.ui.screens.traffic.TrafficViewModel
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficDetailsViewModel
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficFilter
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficOrders
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficPeriod
import io.github.bryanheby.meowz.android.ui.screens.yaml.YamlEditorViewModel
import io.github.bryanheby.meowz.android.ui.util.AppVersions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Hand-written dependency graph.
 *
 * A dozen ViewModels over a handful of singletons does not justify Hilt's
 * annotation processing round; this reads top to bottom.
 */
object AppGraph {

    private lateinit var appContext: Context

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val backend: MeowzBackend by lazy { BackendFactory.create(appContext, scope) }
    val runtime: MeowzRuntimeController get() = backend.runtime
    val controller: ControllerAccess by lazy { ControllerAccess(runtime.lifecycle) }

    /** Survives leaving the Connections screen; see [RecentConnectionsStore]. */
    val recentConnections: RecentConnectionsStore by lazy { RecentConnectionsStore() }
    val profiles: MeowzProfileStore get() = backend.profiles
    val trafficHistory: MeowzTrafficHistoryStore get() = backend.trafficHistory
    val perApp: MeowzPerAppStore get() = backend.perApp
    val installedApps: InstalledAppsRepository by lazy { InstalledAppsRepository(appContext) }

    /** Names of the apps behind connections, shared by the list and the detail page. */
    val appLabels: AppLabels by lazy { AppLabels(scope, installedApps::label) }
    val configValidator: MeowzConfigValidator get() = backend.configValidator
    val overrides: MeowzOverrideStore get() = backend.overrides
    val analytics: Analytics by lazy { Analytics(appContext) }
    val appVersions: AppVersions by lazy { AppVersions(appContext, backend::readEngineVersion) }
    val routeModes: MeowzRouteModeStore get() = backend.routeModes
    val reloadEvents: MeowzReloadEvents get() = backend.reloadEvents

    /** Settings flips it; Home's exit-IP card follows. */
    val showExitIp: ExitIpPreference get() = backend.showExitIp
    private val captivePortal by lazy {
        if (BuildConfig.KSU_DAEMON || BuildConfig.RUSTTIER_PRIVATE_TRIAL) null
        else CaptivePortalPreference(CaptivePortalStore.forContext(appContext))
    }
    val dnsPreference: DnsPreference get() = backend.dnsPreference
    val exitIpLookup: ExitIpLookup by lazy { ExitIpLookup() }
    val ipGeo: MeowzIpGeoStore get() = backend.ipGeo
    val logbook: MeowzLogbookStore get() = backend.logbook
    val trafficLedger: MeowzTrafficLedgerStore get() = backend.trafficLedger
    private val trafficOrders by lazy {
        val prefs = appContext.getSharedPreferences("traffic_orders", Context.MODE_PRIVATE)
        TrafficOrders(
            load = { key -> prefs.getString(key, null) },
            save = { key, value -> prefs.edit().putString(key, value).apply() },
        )
    }
    val faultDiagnostics: MeowzFaultDiagnosticsStore get() = backend.faultDiagnostics
    val tunAddress: MeowzTunAddressStore get() = backend.tunAddress

    /** Proxy detail tests and Home's NAT test, executed over the active backend transport. */
    val proxyProber: ProxyProber by lazy { ProxyProber(runtime.probeTransport) }

    /** Node and route-mode switches, for the exit-IP card; see [RouteChanges]. */
    val routeChanges: RouteChanges by lazy { RouteChanges() }

    /** Settings picks it; each Activity applies it, see `applyThemeMode`. */
    val themeMode: ThemeModePreference get() = backend.themeMode

    /** Settings' "Start on boot"; see [StartOnBootController]. */
    val startOnBoot: StartOnBootController get() = backend.startOnBoot

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * The traffic ledger as [route] narrows it: the Traffic page's or Home's
     * card's (unnarrowed) or a row's, read again every [pollIntervalMs].
     * Built per page, not by [viewModelFactory], as the Traffic page's route
     * carries no ledger arguments.
     */
    fun trafficDetails(
        route: Dest.TrafficDetails,
        pollIntervalMs: Long = TrafficDetailsViewModel.POLL_INTERVAL_MS,
        ranking: Boolean = false,
    ): TrafficDetailsViewModel = TrafficDetailsViewModel(
        filter = TrafficFilter(host = route.host, app = route.app, policy = route.policy, network = route.network),
        period = TrafficPeriod.entries.firstOrNull { it.name == route.period } ?: TrafficPeriod.Today,
        by = TrafficGroup.entries.firstOrNull { it.name == route.by } ?: TrafficGroup.Host,
        read = { from, to, by, filter, order, limit, offset ->
            trafficLedger.read(from, to, by, filter.host, filter.app, filter.policy, filter.network, order, limit, offset)
        },
        clearLedger = trafficLedger::clear,
        appLabels = appLabels.labels,
        requestAppLabels = appLabels::request,
        pollIntervalMs = pollIntervalMs,
        orders = trafficOrders,
        ranking = ranking,
    )

    val viewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            val apiForSession = backend.apiForSession
            return when (modelClass) {
                HomeViewModel::class.java ->
                    HomeViewModel(runtime, controller, profiles, apiForSession, analytics, routeModes, routeChanges)

                ExitIpViewModel::class.java -> ExitIpViewModel(
                    lookup = exitIpLookup::lookup,
                    natType = proxyProber::routedNatType,
                    vpnState = runtime.state,
                    enabled = showExitIp.enabled,
                    routedViaVpn = { backend.isRoutedViaTunnel(appContext) },
                    routeChanges = routeChanges.events,
                )

                ProxyGroupsViewModel::class.java ->
                    ProxyGroupsViewModel(
                        controller,
                        profiles.observeSelected(),
                        apiForSession,
                        routeChanges::notifyChanged,
                        analytics::proxyNodeSelect,
                        profiles::saveSelectedProxy,
                        loadProfileYaml = { id -> profiles.getById(id)?.yamlContent },
                        recordFault = faultDiagnostics::recordUiFault,
                    )

                ProxyServersViewModel::class.java -> ProxyServersViewModel(controller, apiForSession, profiles)

                ProxyEditViewModel::class.java -> ProxyEditViewModel(
                    extras.createSavedStateHandle(),
                    profiles,
                    configValidator,
                )

                ProxyDetailViewModel::class.java -> {
                    val route = extras.createSavedStateHandle().toRoute<Dest.ProxyDetail>()
                    ProxyDetailViewModel(
                        name = route.name,
                        testUrl = route.testUrl,
                        controller = controller,
                        describe = { session, name -> apiForSession(session).proxy(name) },
                        tcpDelay = { session, name, url -> apiForSession(session).testProxyDelay(name, url) },
                        prober = proxyProber,
                    )
                }

                SubscribeViewModel::class.java -> SubscribeViewModel(
                    profiles,
                    configValidator,
                    analytics,
                    RuleSetUpdater(
                        controller = controller,
                        listProviders = { session -> apiForSession(session).ruleProviders() },
                        updateProvider = { session, name -> apiForSession(session).updateRuleProvider(name) },
                    ),
                )

                TrafficViewModel::class.java ->
                    TrafficViewModel(runtime, trafficHistory)

                SettingsViewModel::class.java -> SettingsViewModel(
                    appVersions,
                    showExitIp,
                    themeMode,
                    startOnBoot,
                    readNotificationDetails = FlavorUiHooks::readVpnNotificationDetails,
                    saveNotificationDetails = { enabled -> FlavorUiHooks.saveVpnNotificationDetails(appContext, enabled) },
                    // Fork releases are distributed through this project's GitHub Releases page.
                    latestRelease = null,
                    installedVersion = BuildConfig.VERSION_NAME,
                    captivePortal = captivePortal,
                )

                ConfigurationOverrideViewModel::class.java -> ConfigurationOverrideViewModel(
                    extras.createSavedStateHandle().toRoute<Dest.ConfigurationOverride>().profileId,
                    overrides,
                    dnsPreference,
                    profiles,
                    checkFallbackGeoIp = configValidator::checkFallbackGeoIp,
                    previewProfileOverrides = configValidator::previewProfileOverrides,
                )

                PerAppProxyViewModel::class.java ->
                    PerAppProxyViewModel(
                        perApp,
                        installedApps,
                        analytics,
                        runtime.hostedMode,
                        perApp::inspectApplicationRules,
                    )

                YamlEditorViewModel::class.java ->
                    YamlEditorViewModel(extras.createSavedStateHandle(), profiles, configValidator, analytics)

                ConnectionsViewModel::class.java -> ConnectionsViewModel(controller, apiForSession, recentConnections, appLabels)
                RulesViewModel::class.java -> {
                    val route = extras.createSavedStateHandle().toRoute<Dest.Rules>()
                    RulesViewModel(controller, apiForSession, route.focus, route.runId)
                }

                ConnectionDetailViewModel::class.java -> ConnectionDetailViewModel(
                    id = extras.createSavedStateHandle().toRoute<Dest.ConnectionDetail>().id,
                    store = recentConnections,
                    controller = controller,
                    polling = connectionsPolling(controller, recentConnections) { apiForSession(it).connections().connections },
                    rules = { session -> apiForSession(session).rules() },
                    closeConnection = { session, id -> apiForSession(session).closeConnection(id) },
                    proxies = { session -> apiForSession(session).proxies() },
                    dnsCache = { session, host -> apiForSession(session).dnsResults(search = host) },
                    ipGeo = ipGeo::lookup,
                    appLabel = appLabels::labelOf,
                    connectionNotes = { session, id -> apiForSession(session).connectionNotes(id) },
                )
                DnsViewModel::class.java -> DnsViewModel(
                    controller = controller,
                    flush = { session -> apiForSession(session).flushDnsCache() },
                    fetch = { session, search -> apiForSession(session).dnsResults(search) },
                )
                StatisticsViewModel::class.java -> StatisticsViewModel(
                    controller = controller,
                    session = { runtime.sessionStats() },
                    proxyTraffic = { session -> apiForSession(session).proxyTraffic() },
                )
                LogsViewModel::class.java -> LogsViewModel(controller, apiForSession)
                LogbookViewModel::class.java -> LogbookViewModel(
                    read = { before, since, limit, kind -> logbook.read(before, since, limit, kind = kind) },
                    kindLabel = { kind -> LogbookKinds.of(kind)?.let { appContext.getString(it.label) } },
                )

                else -> error("unknown ViewModel: ${modelClass.name}")
            } as T
        }
    }
}
