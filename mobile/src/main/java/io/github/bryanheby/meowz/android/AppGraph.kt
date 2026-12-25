package io.github.bryanheby.meowz.android

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.toRoute
import io.github.bryanheby.meowz.android.analytics.Analytics
import io.github.bryanheby.meowz.android.api.ControllerAccess
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.bg.MeowzAndroidInstance
import io.github.bryanheby.meowz.android.boot.StartOnBoot
import io.github.bryanheby.meowz.android.boot.StartOnBootPreference
import io.github.bryanheby.meowz.android.net.ExitIpLookup
import io.github.bryanheby.meowz.android.logbook.LogbookReader
import io.github.bryanheby.meowz.android.net.IpGeoLookup
import io.github.bryanheby.meowz.android.net.ProxyProber
import io.github.bryanheby.meowz.android.preference.ConfigurationOverrideStore
import io.github.bryanheby.meowz.android.preference.DnsPreference
import io.github.bryanheby.meowz.android.preference.ExitIpPreference
import io.github.bryanheby.meowz.android.preference.RouteModeStore
import io.github.bryanheby.meowz.android.preference.ThemeModePreference
import io.github.bryanheby.meowz.android.repo.ConfigValidator
import io.github.bryanheby.meowz.android.bg.hostedAppCaptureIssues
import io.github.bryanheby.meowz.android.repo.InstalledAppsRepository
import io.github.bryanheby.meowz.android.repo.PerAppRepository
import io.github.bryanheby.meowz.android.repo.ProfileRepository
import io.github.bryanheby.meowz.android.repo.TrafficHistoryRepository
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficLedgerReader
import io.github.bryanheby.meowz.android.ui.screens.connections.AppLabels
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionDetailViewModel
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionsViewModel
import io.github.bryanheby.meowz.android.ui.screens.connections.RecentConnectionsStore
import io.github.bryanheby.meowz.android.ui.screens.connections.connectionsPolling
import io.github.bryanheby.meowz.android.ui.screens.dns.DnsViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.ExitIpViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.HomeViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.RouteChanges
import io.github.bryanheby.meowz.android.ui.screens.home.defaultNetworkIsVpn
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookKinds
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookViewModel
import io.github.bryanheby.meowz.android.ui.screens.logs.LogsViewModel
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.ConfigurationOverrideViewModel
import io.github.bryanheby.meowz.android.ui.screens.perapp.PerAppProxyViewModel
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.nav.MeowzRustTierHost
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyDetailViewModel
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyGroupsViewModel
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyServersViewModel
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyEditViewModel
import io.github.bryanheby.meowz.android.ui.screens.rules.RulesViewModel
import io.github.bryanheby.meowz.android.ui.screens.settings.SettingsViewModel
import io.github.bryanheby.meowz.android.ui.screens.statistics.StatisticsViewModel
import io.github.bryanheby.meowz.android.ui.screens.subscribe.RuleSetUpdater
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscribeViewModel
import io.github.bryanheby.meowz.android.ui.screens.traffic.TrafficViewModel
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficDetailsViewModel
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficFilter
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficPeriod
import io.github.bryanheby.meowz.android.ui.screens.yaml.YamlEditorViewModel
import io.github.bryanheby.meowz.android.ui.util.AppVersions
import io.github.bryanheby.meowz.android.vpn.ConfigReloader
import io.github.bryanheby.meowz.android.vpn.VpnStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/**
 * Hand-written dependency graph.
 *
 * A dozen ViewModels over a handful of singletons does not justify Hilt's
 * annotation processing round; this reads top to bottom.
 */
object AppGraph {

    private lateinit var appContext: Context

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val api by lazy { MeowzAndroidApi.SessionFactory() }
    val vpn: VpnStateRepository by lazy { VpnStateRepository() }
    val controller: ControllerAccess by lazy { ControllerAccess(vpn.lifecycle) }

    /** Survives leaving the Connections screen; see [RecentConnectionsStore]. */
    val recentConnections: RecentConnectionsStore by lazy { RecentConnectionsStore() }
    val profiles: ProfileRepository by lazy { ProfileRepository() }
    val trafficHistory: TrafficHistoryRepository by lazy { TrafficHistoryRepository() }
    val perApp: PerAppRepository by lazy { PerAppRepository() }
    val installedApps: InstalledAppsRepository by lazy { InstalledAppsRepository(appContext) }

    /** Names of the apps behind connections, shared by the list and the detail page. */
    val appLabels: AppLabels by lazy { AppLabels(scope, installedApps::label) }
    val configValidator: ConfigValidator by lazy { ConfigValidator() }
    val analytics: Analytics by lazy { Analytics(appContext) }
    val appVersions: AppVersions by lazy { AppVersions(appContext) }
    val routeModes: RouteModeStore get() = RouteModeStore.default
    val configReloader: ConfigReloader get() = ConfigReloader.default

    /** Settings flips it; Home's exit-IP card follows. */
    val showExitIp: ExitIpPreference by lazy { ExitIpPreference(scope) }
    val dnsPreference: DnsPreference by lazy {
        DnsPreference(commit = vpn::applyDnsSettings, readStatus = vpn::dnsStatus)
    }
    val exitIpLookup: ExitIpLookup by lazy { ExitIpLookup() }
    val ipGeoLookup: IpGeoLookup by lazy { IpGeoLookup { MeowzAndroidInstance.homeDir(appContext) } }
    val logbookReader: LogbookReader by lazy { LogbookReader(::activeController) { MeowzAndroidInstance.homeDir(appContext) } }
    val trafficLedger: TrafficLedgerReader by lazy { TrafficLedgerReader(::activeController) { MeowzAndroidInstance.homeDir(appContext) } }

    private fun activeController(): MeowzAndroidApi? =
        vpn.lifecycle.value.session?.let(api::forSession)

    /** Proxy detail tests and Home's NAT test, run in `:vpn` over the activity's binding. */
    val proxyProber: ProxyProber by lazy { ProxyProber(vpn) }

    /** Node and route-mode switches, for the exit-IP card; see [RouteChanges]. */
    val routeChanges: RouteChanges by lazy { RouteChanges() }

    /** Settings picks it; each Activity applies it, see `applyThemeMode`. */
    val themeMode: ThemeModePreference by lazy { ThemeModePreference() }

    /** Settings' "Start on boot"; see [StartOnBoot]. */
    val startOnBoot: StartOnBootPreference by lazy {
        StartOnBootPreference(
            read = { StartOnBoot.isEnabled(appContext) },
            write = { StartOnBoot.setEnabled(appContext, it) },
        )
    }

    val rustTierHost: MeowzRustTierHost by lazy {
        MeowzRustTierHost(appContext, vpn, scope)
    }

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
    ): TrafficDetailsViewModel = TrafficDetailsViewModel(
        filter = TrafficFilter(host = route.host, app = route.app, policy = route.policy, network = route.network),
        period = TrafficPeriod.entries.firstOrNull { it.name == route.period } ?: TrafficPeriod.Today,
        by = TrafficGroup.entries.firstOrNull { it.name == route.by } ?: TrafficGroup.Host,
        read = { from, to, by, filter ->
            trafficLedger.read(from, to, by, filter.host, filter.app, filter.policy, filter.network)
        },
        clearLedger = trafficLedger::clear,
        appLabels = appLabels.labels,
        requestAppLabels = appLabels::request,
        pollIntervalMs = pollIntervalMs,
    )

    val viewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            when (modelClass) {
                HomeViewModel::class.java ->
                    HomeViewModel(vpn, controller, profiles, api::forSession, analytics, routeModes, routeChanges)

                ExitIpViewModel::class.java -> ExitIpViewModel(
                    lookup = exitIpLookup::lookup,
                    natType = proxyProber::routedNatType,
                    vpnState = vpn.state,
                    enabled = showExitIp.enabled,
                    routedViaVpn = appContext::defaultNetworkIsVpn,
                    routeChanges = routeChanges.events,
                )

                ProxyGroupsViewModel::class.java ->
                    ProxyGroupsViewModel(
                        controller, profiles.observeSelected(), api::forSession, routeChanges::notifyChanged,
                        analytics::proxyNodeSelect, profiles::saveSelectedProxy,
                        loadProfileYaml = { id -> profiles.getById(id)?.yamlContent },
                    )

                ProxyServersViewModel::class.java -> ProxyServersViewModel(controller, api::forSession, profiles)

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
                        describe = { session, name -> api.forSession(session).proxy(name) },
                        tcpDelay = { session, name, url -> api.forSession(session).testProxyDelay(name, url) },
                        prober = proxyProber,
                    )
                }

                SubscribeViewModel::class.java -> SubscribeViewModel(
                    profiles,
                    configValidator,
                    analytics,
                    RuleSetUpdater(
                        controller = controller,
                        listProviders = { session -> api.forSession(session).ruleProviders() },
                        updateProvider = { session, name -> api.forSession(session).updateRuleProvider(name) },
                    ),
                )

                TrafficViewModel::class.java ->
                    TrafficViewModel(vpn, trafficHistory)

                SettingsViewModel::class.java -> SettingsViewModel(
                    appVersions,
                    showExitIp,
                    themeMode,
                    startOnBoot,
                    appContext,
                    // Fork releases are distributed through this project’s GitHub Releases page.
                    latestRelease = null,
                    installedVersion = BuildConfig.VERSION_NAME,
                )

                ConfigurationOverrideViewModel::class.java -> ConfigurationOverrideViewModel(
                    extras.createSavedStateHandle().toRoute<Dest.ConfigurationOverride>().profileId,
                    ConfigurationOverrideStore.default,
                    dnsPreference,
                    profiles,
                )

                PerAppProxyViewModel::class.java ->
                    PerAppProxyViewModel(perApp, installedApps, analytics, vpn.hostedMode) { mode, packages ->
                        hostedAppCaptureIssues(appContext, mode, packages)
                    }

                YamlEditorViewModel::class.java ->
                    YamlEditorViewModel(extras.createSavedStateHandle(), profiles, configValidator, analytics)

                ConnectionsViewModel::class.java -> ConnectionsViewModel(controller, api::forSession, recentConnections, appLabels)
                RulesViewModel::class.java -> {
                    val route = extras.createSavedStateHandle().toRoute<Dest.Rules>()
                    RulesViewModel(controller, api::forSession, route.focus, route.runId)
                }

                ConnectionDetailViewModel::class.java -> ConnectionDetailViewModel(
                    id = extras.createSavedStateHandle().toRoute<Dest.ConnectionDetail>().id,
                    store = recentConnections,
                    controller = controller,
                    polling = connectionsPolling(controller, recentConnections) { api.forSession(it).connections().connections },
                    rules = { session -> api.forSession(session).rules() },
                    closeConnection = { session, id -> api.forSession(session).closeConnection(id) },
                    proxies = { session -> api.forSession(session).proxies() },
                    dnsCache = { session, host -> api.forSession(session).dnsResults(search = host) },
                    ipGeo = ipGeoLookup::lookup,
                    appLabel = appLabels::labelOf,
                    connectionNotes = { session, id -> api.forSession(session).connectionNotes(id) },
                )
                DnsViewModel::class.java -> DnsViewModel(
                    controller = controller,
                    flush = { session -> api.forSession(session).flushDnsCache() },
                    fetch = { session, search -> api.forSession(session).dnsResults(search) },
                )
                StatisticsViewModel::class.java -> StatisticsViewModel(
                    controller = controller,
                    // A binder call into :vpn; not on the main thread.
                    session = { withContext(Dispatchers.IO) { vpn.sessionStats() } },
                    proxyTraffic = { session -> api.forSession(session).proxyTraffic() },
                )
                LogsViewModel::class.java -> LogsViewModel(controller, api::forSession)
                LogbookViewModel::class.java -> LogbookViewModel(
                    read = { before, since, limit, kind -> logbookReader.read(before, since, limit, kind = kind) },
                    kindLabel = { kind -> LogbookKinds.of(kind)?.let { appContext.getString(it.label) } },
                )

                else -> error("unknown ViewModel: ${modelClass.name}")
            } as T
    }
}
