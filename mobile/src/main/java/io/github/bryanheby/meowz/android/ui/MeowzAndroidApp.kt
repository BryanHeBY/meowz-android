package io.github.bryanheby.meowz.android.ui

import android.provider.Settings
import io.github.bryanheby.meowz.android.bg.ServiceNotification
import org.rusttier.android.ui.RustTierAppScreen

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.bg.BaseService
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.ui.components.MeowzAndroidScaffold
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.nav.ObserveMeowzRustTier
import io.github.bryanheby.meowz.android.core.BuildConfig as CoreBuildConfig
import io.github.bryanheby.meowz.android.ui.nav.RustTierUiDestination
import io.github.bryanheby.meowz.android.ui.nav.TABS
import io.github.bryanheby.meowz.android.ui.nav.trafficDrillDown
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidDarkColors
import io.github.bryanheby.meowz.android.ui.theme.LocalMeowzAndroidColors
import io.github.bryanheby.meowz.android.ui.theme.MeowzRustTierTheme
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionDetailScreen
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionDetailViewModel
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionsActions
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionsScreen
import io.github.bryanheby.meowz.android.ui.screens.connections.ConnectionsViewModel
import io.github.bryanheby.meowz.android.ui.screens.dns.DnsScreen
import io.github.bryanheby.meowz.android.ui.screens.dns.DnsViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.ExitIpViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.HomeScreen
import io.github.bryanheby.meowz.android.ui.screens.home.HomeViewModel
import io.github.bryanheby.meowz.android.ui.screens.home.TOP_TRAFFIC_GROUPS
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookActions
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookScreen
import io.github.bryanheby.meowz.android.ui.screens.logbook.LogbookViewModel
import io.github.bryanheby.meowz.android.ui.screens.logs.LogsActions
import io.github.bryanheby.meowz.android.ui.screens.logs.LogsScreen
import io.github.bryanheby.meowz.android.ui.screens.logs.LogsViewModel
import io.github.bryanheby.meowz.android.ui.screens.perapp.AppPickerMenu
import io.github.bryanheby.meowz.android.ui.screens.overrideconfig.ConfigurationOverrideRoute
import io.github.bryanheby.meowz.android.ui.screens.perapp.PerAppProxyScreen
import io.github.bryanheby.meowz.android.ui.screens.perapp.PerAppProxyViewModel
import io.github.bryanheby.meowz.android.ui.screens.proxies.AdaptiveMemberProbeAction
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyDetailScreen
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyDetailViewModel
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyGroupsScreen
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyGroupsTipsDialog
import io.github.bryanheby.meowz.android.ui.screens.proxies.ProxyGroupsViewModel
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyServersScreen
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyServersViewModel
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyEditScreen
import io.github.bryanheby.meowz.android.ui.screens.providers.ProxyEditViewModel
import io.github.bryanheby.meowz.android.ui.screens.rules.RulesScreen
import io.github.bryanheby.meowz.android.ui.screens.rules.RulesViewModel
import io.github.bryanheby.meowz.android.ui.screens.settings.SettingsEvent
import io.github.bryanheby.meowz.android.ui.screens.settings.SettingsScreen
import io.github.bryanheby.meowz.android.ui.screens.settings.SettingsViewModel
import io.github.bryanheby.meowz.android.ui.screens.statistics.StatisticsScreen
import io.github.bryanheby.meowz.android.ui.screens.statistics.StatisticsViewModel
import io.github.bryanheby.meowz.android.ui.screens.subscribe.InstallConfigDialog
import io.github.bryanheby.meowz.android.ui.screens.subscribe.InstallConfigLink
import io.github.bryanheby.meowz.android.ui.screens.subscribe.ProfileUi
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscribeEvent
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscribeViewModel
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscriptionBusyOverlay
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscriptionDialog
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscriptionQrDialog
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscriptionScanActivity
import io.github.bryanheby.meowz.android.ui.screens.subscribe.SubscriptionsScreen
import io.github.bryanheby.meowz.android.ui.screens.subscribe.copyName
import io.github.bryanheby.meowz.android.ui.screens.subscribe.messageRes
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficDetailsActions
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficDetailsScreen
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.trafficRowName
import io.github.bryanheby.meowz.android.ui.screens.utility.UtilityScreen
import io.github.bryanheby.meowz.android.ui.screens.yaml.YamlEditorActions
import io.github.bryanheby.meowz.android.ui.screens.yaml.YamlEditorScreen
import io.github.bryanheby.meowz.android.ui.screens.yaml.YamlEditorViewModel
import io.github.bryanheby.meowz.android.ui.screens.yaml.rememberSoraEditorHandle
import io.github.bryanheby.meowz.android.ui.nav.ZeroTierUi
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import io.github.bryanheby.meowz.android.ui.util.openUrl
import io.github.bryanheby.meowz.android.ui.util.readText
import io.github.bryanheby.meowz.android.ui.util.rememberClipboardText
import io.github.bryanheby.meowz.android.ui.util.rememberNotificationPermissionRequest
import io.github.bryanheby.meowz.android.ui.util.writeText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Root of the Compose UI: four tabs plus the pushed detail screens.
 *
 * @param autoConnect set by the e2e harness via `--ez auto_connect true`.
 * @param installLink an install-config link the app was opened with, until the
 *   user has answered it; [onInstallLinkHandled] clears it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun MeowzAndroidApp(
    autoConnect: Boolean = false,
    installLink: InstallConfigLink? = null,
    onInstallLinkHandled: () -> Unit = {},
) {
    val navController = rememberNavController()
    val snackbarHost = remember { SnackbarHostState() }
    ProfileReloadNotice(snackbarHost)

    Box(
        // Exposes every Modifier.testTag as a resource-id in uiautomator dumps,
        // so e2e can wait on a stable id instead of localized text.
        modifier = Modifier
            .fillMaxSize()
            .semantics { testTagsAsResourceId = true },
    ) {
        MeowzAndroidNavHost(
            navController = navController,
            snackbarHost = snackbarHost,
            autoConnect = autoConnect,
            installLink = installLink,
            onInstallLinkHandled = onInstallLinkHandled,
        )
    }
}

/**
 * Says so when a profile change restarts the connected VPN, or when an update
 * fails the engine's check and the VPN keeps its current config. Profiles
 * change on several screens (and in the background), so this sits at the
 * root; the restart itself is `ConfigReloader`'s. Collected only while
 * started, and the flows do not replay, so nothing is announced late.
 */
@Composable
private fun ProfileReloadNotice(snackbarHost: SnackbarHostState) {
    val reconnecting = stringResource(R.string.home_reconnecting_profile)
    val rejected = stringResource(R.string.home_profile_rejected)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, reconnecting, rejected) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val reloader = AppGraph.configReloader
            launch {
                AppGraph.vpn.dnsIssues.collect { snackbarHost.showSnackbar(it.message) }
            }
            merge(
                reloader.reloads.map { reconnecting },
                // The engine's error goes to the log only; it runs too long
                // for a snackbar.
                reloader.rejected.map { rejected },
            ).collect { message ->
                // Both only matter while the VPN is up: the broadcast is a
                // no-op otherwise, and a rejected update kept nothing from it.
                if (AppGraph.vpn.state.value == BaseService.State.Connected) {
                    snackbarHost.showSnackbar(message)
                }
            }
        }
    }
}

@Composable
private fun MeowzAndroidNavHost(
    navController: NavHostController,
    snackbarHost: SnackbarHostState,
    autoConnect: Boolean,
    installLink: InstallConfigLink?,
    onInstallLinkHandled: () -> Unit,
) {
    val backStackEntry by navController.currentBackStackEntryAsState()
    val onTab = TABS.any { tab ->
        backStackEntry?.destination?.hierarchy?.any { it.hasRoute(tab.dest::class) } == true
    }
    val scope = rememberCoroutineScope()


    ObserveMeowzRustTier(AppGraph.rustTierHost)
    LaunchedEffect(Unit) {
        AppGraph.rustTierHost.uiMessages.collect { snackbarHost.showSnackbar(it) }
    }

    NavHost(navController = navController, startDestination = Dest.Home) {
        composable<Dest.Home> {
            HomeRoute(
                snackbarHost = snackbarHost,
                autoConnect = autoConnect,
                onOpenSubscriptions = {
                    navController.navigate(Dest.Subscriptions) { launchSingleTop = true }
                },
                onProxyServers = { navController.navigate(Dest.ProxyServers) },
                onZeroTier = { ZeroTierUi.tab?.let { navController.navigateToTab(it.dest) } },
                onOpenRustTier = if (CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL) {
                    { navController.navigateToTab(RustTierUiDestination) }
                } else null,
                onRules = { navController.navigate(Dest.Rules()) },
                onOpenTraffic = { route -> navController.navigate(route) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }
        composable<RustTierUiDestination> {
            if (CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL) {
                val darkTheme = LocalMeowzAndroidColors.current == MeowzAndroidDarkColors
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                var peerPage by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(Unit) { AppGraph.rustTierHost.onTabOpened() }
                androidx.compose.runtime.DisposableEffect(lifecycle, peerPage) {
                    fun sync() = AppGraph.rustTierHost.onForegroundChanged(
                        visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                        observePeers = peerPage && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    )
                    val observer = androidx.lifecycle.LifecycleEventObserver { _, _ -> sync() }
                    lifecycle.addObserver(observer)
                    sync()
                    onDispose {
                        lifecycle.removeObserver(observer)
                        AppGraph.rustTierHost.onForegroundChanged(visible = false, observePeers = false)
                    }
                }
                Scaffold(
                    modifier = Modifier.fillMaxSize().imePadding(),
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = { BottomBar(navController, onTab) },
                    snackbarHost = { SnackbarHost(snackbarHost) },
                ) { hostPadding ->
                    Box(
                        Modifier.fillMaxSize()
                            .padding(hostPadding)
                            .consumeWindowInsets(hostPadding),
                    ) {
                        MeowzRustTierTheme(darkTheme = darkTheme) {
                            RustTierAppScreen(
                                host = AppGraph.rustTierHost,
                                showBrandHeader = true,
                                applyStatusBarsPadding = true,
                                handleTopLevelTabBack = false,
                                onPeerPageChanged = { peerPage = it },
                                preferencesPrefix = "rtui_",
                            )
                        }
                    }
                }
            }
        }
        composable<Dest.ProxyGroups> {
            ProxyGroupsRoute(
                snackbarHost = snackbarHost,
                onOpenNode = { node, testUrl, adaptiveGroup ->
                    navController.navigate(Dest.ProxyDetail(node, testUrl, adaptiveGroup))
                },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }
        composable<Dest.Utility> {
            UtilityRoute(
                onTraffic = { navController.navigate(Dest.Traffic()) },
                onConnections = { navController.navigate(Dest.Connections) },
                onLogs = { navController.navigate(Dest.Logs) },
                onDns = { navController.navigate(Dest.Dns) },
                onStatistics = { navController.navigate(Dest.Statistics) },
                onLogbook = { navController.navigate(Dest.Logbook) },
                onFaultDiagnostics = { navController.navigate(Dest.FaultDiagnostics) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }
        ZeroTierUi.register(this) { BottomBar(navController, onTab) }
        composable<Dest.Settings> {
            SettingsRoute(
                snackbarHost = snackbarHost,
                onPerAppProxy = { navController.navigate(Dest.PerAppProxy) },
                onConfigurationOverride = { navController.navigate(Dest.ConfigurationOverride()) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }

        composable<Dest.Subscriptions> { entry ->
            // Home's entry is always on the stack under this page, so the
            // ViewModel lives there: an add or refresh still running when the
            // user goes back has to finish, not be cancelled with the page.
            val home = remember(entry) { navController.getBackStackEntry<Dest.Home>() }
            SubscriptionsRoute(
                viewModelOwner = home,
                snackbarHost = snackbarHost,
                installLink = installLink,
                onInstallLinkHandled = onInstallLinkHandled,
                onEditYaml = { navController.navigate(Dest.YamlEditor(it)) },
                onConfigurationOverride = { navController.navigate(Dest.ConfigurationOverride(it)) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.ProxyServers> {
            ProxyServersRoute(
                snackbarHost = snackbarHost,
                onBack = navController::popBackStack,
                onEditProfile = { profileId, name -> navController.navigate(Dest.ProxyEdit(profileId, name)) },
            )
        }
        composable<Dest.ProxyEdit> { ProxyEditRoute(onBack = navController::popBackStack) }
        composable<Dest.PerAppProxy> {
            PerAppProxyRoute(snackbarHost = snackbarHost, onBack = navController::popBackStack)
        }
        composable<Dest.ConfigurationOverride> { entry ->
            val home = remember(entry) { navController.getBackStackEntry<Dest.Home>() }
            val routeModeOwner: HomeViewModel = viewModel(
                viewModelStoreOwner = home,
                factory = AppGraph.viewModelFactory,
            )
            ConfigurationOverrideRoute(routeModeOwner, snackbarHost, onBack = navController::popBackStack)
        }
        composable<Dest.YamlEditor> { entry ->
            YamlEditorRoute(
                snackbarHost = snackbarHost,
                onOpenCopy = { copyId, notice ->
                    // The copy's editor takes the viewer's place, so Back
                    // from it returns to the Subscriptions page. The notice
                    // runs in this scope: the viewer's ends as it leaves and
                    // would dismiss the snackbar with it.
                    navController.navigate(Dest.YamlEditor(copyId)) {
                        popUpTo(entry.destination.id) { inclusive = true }
                    }
                    scope.launch { snackbarHost.showSnackbar(notice) }
                },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.Traffic> { entry ->
            TrafficRoute(
                route = entry.toRoute<Dest.Traffic>(),
                onOpen = { route -> navController.navigate(route) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.TrafficDetails> { entry ->
            TrafficDetailsRoute(
                route = entry.toRoute<Dest.TrafficDetails>(),
                onOpen = { route -> navController.navigate(route) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.Connections> {
            ConnectionsRoute(
                snackbarHost = snackbarHost,
                onOpen = { id -> navController.navigate(Dest.ConnectionDetail(id)) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.ConnectionDetail> {
            ConnectionDetailRoute(
                snackbarHost = snackbarHost,
                onOpenRule = { index, runId -> navController.navigate(Dest.Rules(focus = index, runId = runId)) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.Rules> { RulesRoute(onBack = navController::popBackStack) }
        composable<Dest.Logs> { LogsRoute(onBack = navController::popBackStack) }
        composable<Dest.Dns> { DnsRoute(onBack = navController::popBackStack) }
        composable<Dest.Statistics> { StatisticsRoute(onBack = navController::popBackStack) }
        composable<Dest.FaultDiagnostics> {
            MeowzAndroidScaffold(
                title = stringResource(R.string.fault_diagnostics_title),
                navigationIcon = { BackButton(navController::popBackStack) },
            ) { padding ->
                io.github.bryanheby.meowz.android.ui.screens.diagnostics.FaultDiagnosticsScreen(padding)
            }
        }
        composable<Dest.Logbook> { LogbookRoute(onBack = navController::popBackStack) }
        composable<Dest.ProxyDetail> { entry ->
            val route = entry.toRoute<Dest.ProxyDetail>()
            val groupViewModel: ProxyGroupsViewModel? = if (route.adaptiveGroup == null) null else {
                val owner = remember(entry) { navController.getBackStackEntry<Dest.ProxyGroups>() }
                viewModel(viewModelStoreOwner = owner, factory = AppGraph.viewModelFactory)
            }
            ProxyDetailRoute(route, groupViewModel, onBack = navController::popBackStack)
        }
    }

    // A link is answered on the Subscriptions page, where the new subscription
    // then shows up; the page is pushed over Home, as Home's button does. If
    // the page is already open it is left alone, even under the YAML editor
    // (only reachable from it): reopening the page would pop the editor and
    // drop unsaved edits, so the prompt waits until the user is back on it.
    LaunchedEffect(installLink) {
        if (installLink == null) return@LaunchedEffect
        val current = navController.currentDestination
        val onPage = current?.hasRoute(Dest.Subscriptions::class) == true ||
            current?.hasRoute(Dest.YamlEditor::class) == true
        if (!onPage) {
            navController.navigateToTab(Dest.Home)
            navController.navigate(Dest.Subscriptions) { launchSingleTop = true }
        }
    }
}

@Composable
private fun BottomBar(navController: NavHostController, visible: Boolean) {
    if (!visible) return
    val backStackEntry by navController.currentBackStackEntryAsState()
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        TABS.forEach { tab ->
            val selected = backStackEntry?.destination?.hierarchy
                ?.any { it.hasRoute(tab.dest::class) } == true
            NavigationBarItem(
                selected = selected,
                onClick = { navController.navigateToTab(tab.dest) },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = { Text(stringResource(tab.label)) },
                modifier = Modifier.testTag(tab.testTag),
                // M3 defaults the selected pill to secondaryContainer, which is
                // the ginger brand accent here — selection has to read as the
                // blue accent, same as the iOS tab bar.
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = MaterialTheme.meowzAndroid.mutedText,
                    unselectedTextColor = MaterialTheme.meowzAndroid.mutedText,
                ),
            )
        }
    }
}

private fun NavHostController.navigateToTab(dest: Dest) {
    navigate(dest) {
        // Restores each tab's saved scroll/search state, the equivalent of
        // Flutter's IndexedStack.
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

// -----------------------------------------------------------------------------
// Routes
// -----------------------------------------------------------------------------

@Composable
private fun HomeRoute(
    snackbarHost: SnackbarHostState,
    autoConnect: Boolean,
    onOpenSubscriptions: () -> Unit,
    onProxyServers: () -> Unit,
    onZeroTier: () -> Unit,
    onOpenRustTier: (() -> Unit)?,
    onRules: () -> Unit,
    onOpenTraffic: (Dest) -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val viewModel: HomeViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Today's ledger for the top traffic card, apps first. Home is shown
    // the most, and the engine writes about once a minute, so it reads half
    // as often as the Traffic page.
    val topTraffic = viewModel(key = "home_top_traffic") {
        AppGraph.trafficDetails(
            Dest.TrafficDetails(by = TOP_TRAFFIC_GROUPS.first().name),
            pollIntervalMs = TOP_TRAFFIC_POLL_MS,
        )
    }
    val topTrafficState by topTraffic.uiState.collectAsStateWithLifecycle()
    val exitIp: ExitIpViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val exitIpState by exitIp.uiState.collectAsStateWithLifecycle()
    val exitNatState by exitIp.natState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val askForNotifications = rememberNotificationPermissionRequest()
    val scope = rememberCoroutineScope()
    val startRefused = stringResource(R.string.home_start_refused)
    val noProxyProfile = stringResource(io.github.bryanheby.meowz.android.core.R.string.vpn_start_select_profile)
    val permissionDeclined = stringResource(R.string.home_vpn_permission_declined)
    val stopRefused = stringResource(R.string.home_vpn_stop_refused)
    val serviceIssue by AppGraph.vpn.serviceIssue.collectAsStateWithLifecycle()
    var localVpnIssue by rememberSaveable { mutableStateOf<String?>(null) }
    ControllerActionNotice(viewModel.routeModeFailed, R.string.home_route_mode_failed, snackbarHost)
    val forwardingFailed = ZeroTierUi.forwardingError?.let { stringResource(it) }

    fun startVpn() {
        if (!startVpnService(context)) {
            localVpnIssue = startRefused
            return
        }
        // After the start, never before: the VPN must not wait on this answer.
        askForNotifications()
    }

    val vpnPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) startVpn()
        else localVpnIssue = permissionDeclined
    }

    fun connect() {
        viewModel.onConnectRequested()
        localVpnIssue = null
        try {
            val intent = android.net.VpnService.prepare(context)
            if (intent == null) startVpn() else vpnPermission.launch(intent)
        } catch (_: SecurityException) {
            localVpnIssue = permissionDeclined
        } catch (_: android.content.ActivityNotFoundException) {
            localVpnIssue = permissionDeclined
        }
    }

    // The :vpn process can be killed while backgrounded, leaving stale state.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onResume() }

    // Preserves the harness contract: launch with auto_connect and the VPN
    // starts once the service reports it has settled.
    var autoConnectHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(autoConnect, state.state) {
        if (autoConnect && !autoConnectHandled && state.state == BaseService.State.Stopped) {
            autoConnectHandled = true
            connect()
        }
    }

    MeowzAndroidScaffold(
        title = stringResource(if (io.github.bryanheby.meowz.android.BuildConfig.ZEROTIER || CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL) R.string.app_name else R.string.app_name_lite),
        bottomBar = bottomBar,
        actions = {
            IconButton(
                onClick = onOpenSubscriptions,
                modifier = Modifier.testTag("home_subscriptions"),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ViewList,
                    contentDescription = stringResource(R.string.subs_title),
                )
            }
        },
    ) { padding ->
        HomeScreen(
            state = state,
            contentPadding = padding,
            vpnIssue = localVpnIssue ?: serviceIssue,
            onToggle = { checked ->
                if (CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL) {
                    localVpnIssue = null
                    if (checked) {
                        if (state.hasProfile) connect() else localVpnIssue = noProxyProfile
                    } else if (!io.github.bryanheby.meowz.android.bg.VpnService.stopProxy(context)) {
                        localVpnIssue = stopRefused
                    }
                } else if (checked) {
                    connect()
                } else {
                    localVpnIssue = null
                    try {
                        viewModel.onDisconnect(context)
                    } catch (_: SecurityException) {
                        localVpnIssue = stopRefused
                    }
                }
            },
            onToggleProxyForwarding = { enabled ->
                if (forwardingFailed != null) scope.launch {
                    if (viewModel.setProxyForwarding(enabled) != 0) {
                        snackbarHost.showSnackbar(forwardingFailed)
                    }
                }
            },
            onSelectRouteMode = viewModel::onSelectRouteMode,
            onRetryRouteMode = viewModel::refreshRouteMode,
            exitIp = exitIpState,
            exitNat = exitNatState,
            onRefreshExitIp = exitIp::refresh,
            onOpenSubscriptions = onOpenSubscriptions,
            onProxyServers = onProxyServers,
            onZeroTier = onZeroTier,
            onOpenRustTier = onOpenRustTier,
            onRules = onRules,
            topTraffic = topTrafficState,
            appIcon = AppGraph.installedApps::icon,
            onTopTrafficGroup = topTraffic::onGroupChange,
            onOpenTraffic = { group -> onOpenTraffic(Dest.Traffic(by = group.name)) },
            onOpenTrafficRow = { group, row ->
                trafficDrillDown(topTraffic.filter, topTrafficState.period, group, row.name)?.let(onOpenTraffic)
            },
        )
    }
    // ProfileReloadNotice's snackbars: a background update can restart the
    // VPN while Home is showing.
    SnackbarHost(snackbarHost)
}

/** How often Home's top traffic card reads the ledger again while shown. */
private const val TOP_TRAFFIC_POLL_MS = 30_000L

/** False when the system refused the start; the switch stays off by itself. */
private fun startVpnService(context: android.content.Context): Boolean =
    // startForegroundService under the hood: the service answers its watchdog
    // with startForeground() on every onStartCommand path.
    try {
        io.github.bryanheby.meowz.android.bg.VpnService.start(context)
    } catch (e: IllegalStateException) {
        // Switch state follows the service's own stateChanged callback.
        Timber.w(e, "startVpnService refused")
        false
    }

/**
 * The Subscriptions page, with everything its rows need around it: the file
 * and QR launchers, the export flow, the dialogs. Install-config links are
 * answered here too; [MeowzAndroidNavHost] brings them to this page.
 */
@Composable
private fun SubscriptionsRoute(
    viewModelOwner: ViewModelStoreOwner,
    snackbarHost: SnackbarHostState,
    installLink: InstallConfigLink?,
    onInstallLinkHandled: () -> Unit,
    onEditYaml: (Long) -> Unit,
    onConfigurationOverride: (Long) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel: SubscribeViewModel =
        viewModel(viewModelStoreOwner = viewModelOwner, factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = rememberClipboardText()

    var dialogFor by remember { mutableStateOf<ProfileUi?>(null) }
    var dialogOpen by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<ProfileUi?>(null) }
    var qrFor by remember { mutableStateOf<ProfileUi?>(null) }
    // The raw text, so it survives recreation; parsed again below.
    var scanned by rememberSaveable { mutableStateOf<String?>(null) }
    val scannedLink = remember(scanned) {
        scanned?.let(InstallConfigLink::parseScanned) as? InstallConfigLink.Valid
    }

    // Hoisted out of the callbacks: resolving resources through LocalContext
    // inside a lambda skips Compose's configuration tracking.
    val clipboardEmpty = stringResource(R.string.subs_clipboard_empty)
    val exportSaved = stringResource(R.string.subs_export_saved)
    val exportFailedFmt = stringResource(R.string.subs_export_failed)
    val importedFmt = stringResource(R.string.subs_imported)
    val importFailedFmt = stringResource(R.string.subs_import_failed)
    val updatedFmt = stringResource(R.string.subs_updated)
    val duplicatedFmt = stringResource(R.string.subs_duplicated)
    val refreshFailedFmt = stringResource(R.string.subs_refresh_failed)
    // Plurals need the count, so they are resolved when an event lands.
    val resources = LocalResources.current
    val linkRejected = (installLink as? InstallConfigLink.Invalid)
        ?.let { stringResource(it.reason.messageRes()) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = context.readText(uri)
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "config"
            if (content != null) {
                viewModel.import(name, content)
            } else {
                snackbarHost.showSnackbar(String.format(importFailedFmt, name))
            }
        }
    }

    // The scanner only returns codes parseScanned accepts.
    val scanLauncher = rememberLauncherForActivityResult(
        SubscriptionScanActivity.Contract(),
    ) { text -> if (text != null) scanned = text }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-yaml"),
    ) { uri ->
        val profile = pendingExport ?: return@rememberLauncherForActivityResult
        pendingExport = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val yaml = viewModel.yamlOf(profile.id)
            if (context.writeText(uri, yaml)) {
                viewModel.onExported()
                snackbarHost.showSnackbar(exportSaved)
            } else {
                snackbarHost.showSnackbar(String.format(exportFailedFmt, profile.name))
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            val message = when (event) {
                is SubscribeEvent.Imported -> String.format(importedFmt, event.name)
                is SubscribeEvent.Updated -> String.format(updatedFmt, event.name)
                is SubscribeEvent.Duplicated -> String.format(duplicatedFmt, event.name)
                is SubscribeEvent.ImportFailed -> String.format(importFailedFmt, event.reason)
                is SubscribeEvent.RefreshFailed -> String.format(refreshFailedFmt, event.reason)
                is SubscribeEvent.Failure -> event.reason
                is SubscribeEvent.RuleSetsUpdated ->
                    resources.getQuantityString(R.plurals.subs_rule_sets_updated, event.count, event.count)
                is SubscribeEvent.RuleSetsUpdateFailed ->
                    resources.getQuantityString(R.plurals.subs_rule_sets_update_failed, event.count, event.count)
            }
            snackbarHost.showSnackbar(message)
        }
    }

    // A rejected link has nothing to confirm: say why and drop it. The snackbar
    // runs in [scope] because clearing the link restarts this effect, which
    // would cancel it mid-display.
    LaunchedEffect(linkRejected) {
        if (linkRejected == null) return@LaunchedEffect
        onInstallLinkHandled()
        scope.launch { snackbarHost.showSnackbar(linkRejected) }
    }

    MeowzAndroidScaffold(
        title = stringResource(R.string.subs_title),
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize()) {
            SubscriptionsScreen(
                state = state,
                contentPadding = padding,
                onSelect = viewModel::select,
                onEdit = { dialogFor = it; dialogOpen = true },
                onEditYaml = onEditYaml,
                onConfigurationOverride = onConfigurationOverride,
                onDuplicate = viewModel::duplicate,
                onRefresh = viewModel::refresh,
                onUpdateRuleSets = viewModel::updateRuleSets,
                onExport = { profile ->
                    pendingExport = profile
                    exportLauncher.launch("${profile.name}.yaml")
                },
                onShareQr = { qrFor = it },
                onDelete = viewModel::delete,
                onAddFromUrl = { dialogFor = null; dialogOpen = true },
                onScanQr = { scanLauncher.launch(Unit) },
                onImportFromFile = { importLauncher.launch(arrayOf("*/*")) },
            )
            if (state.busy) SubscriptionBusyOverlay()
        }
    }

    if (dialogOpen) {
        val editing = dialogFor
        SubscriptionDialog(
            initial = editing,
            onDismiss = { dialogOpen = false },
            onConfirm = { name, url, autoUpdate, intervalHours ->
                dialogOpen = false
                if (editing == null) {
                    viewModel.add(name, url, autoUpdate, intervalHours)
                } else {
                    viewModel.update(editing.id, name, url, autoUpdate, intervalHours)
                }
            },
            clipboardText = clipboard,
            onClipboardEmpty = { scope.launch { snackbarHost.showSnackbar(clipboardEmpty) } },
        )
    }
    if (installLink is InstallConfigLink.Valid) {
        // Same path as "Add from URL", so the busy overlay and failure
        // snackbar behave identically.
        InstallConfigDialog(
            link = installLink,
            onDismiss = onInstallLinkHandled,
            onConfirm = {
                onInstallLinkHandled()
                viewModel.add(installLink.name, installLink.url)
            },
        )
    }
    scannedLink?.let { link ->
        InstallConfigDialog(
            link = link,
            title = stringResource(R.string.subs_scan_confirm_title),
            onDismiss = { scanned = null },
            onConfirm = {
                scanned = null
                viewModel.add(link.name, link.url)
            },
        )
    }
    qrFor?.let { profile ->
        SubscriptionQrDialog(profile = profile, onDismiss = { qrFor = null })
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun ControllerActionNotice(
    failures: Flow<Unit>,
    message: Int,
    host: SnackbarHostState,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val text = stringResource(message)
    LaunchedEffect(failures, lifecycle, text) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            failures.collect { host.showSnackbar(text) }
        }
    }
}

@Composable
private fun ProxyGroupsRoute(
    snackbarHost: SnackbarHostState,
    onOpenNode: (node: String, testUrl: String?, adaptiveGroup: String?) -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val viewModel: ProxyGroupsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    val deepTesting by viewModel.deepTesting.collectAsStateWithLifecycle()
    val deepResults by viewModel.deepResults.collectAsStateWithLifecycle()
    val deepError by viewModel.deepError.collectAsStateWithLifecycle()
    val deepCancelling by viewModel.deepCancelling.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.stopTests() }
    ControllerActionNotice(viewModel.selectionFailed, R.string.proxy_groups_select_failed, snackbarHost)
    var showTips by rememberSaveable { mutableStateOf(false) }

    MeowzAndroidScaffold(
        title = stringResource(R.string.proxy_groups_title),
        opaqueTopBar = true,
        bottomBar = bottomBar,
        actions = {
            IconButton(onClick = { showTips = true }, modifier = Modifier.testTag("proxy_groups_tips")) {
                Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.proxy_groups_tips))
            }
        },
    ) { padding ->
        ProxyGroupsScreen(
            state = state,
            contentPadding = padding,
            onToggleExpanded = viewModel::onToggleExpanded,
            onSelectNode = viewModel::onSelectNode,
            onTestGroup = viewModel::onTestGroup,
            deepTesting = deepTesting,
            deepCancelling = deepCancelling,
            deepResults = deepResults,
            deepError = deepError,
            onDeepCancel = viewModel::onCancelDeepTest,
            onDeepDismiss = viewModel::dismissDeepResult,
            onDeepTest = { g, m, d, u, a -> viewModel.onDeepTest(g, m, d, u, a) },
            onDeepTestMembers = { group, members, download, upload, apply ->
                viewModel.onDeepTest(group, null, download, upload, apply, members)
            },
            onRetry = viewModel::onRetry,
            onOpenNode = onOpenNode,
        )
    }
    SnackbarHost(snackbarHost)
    if (showTips) ProxyGroupsTipsDialog(onDismiss = { showTips = false })
}

@Composable
private fun ProxyDetailRoute(
    route: Dest.ProxyDetail,
    groupViewModel: ProxyGroupsViewModel?,
    onBack: () -> Unit,
) {
    val viewModel: ProxyDetailViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.stopAll() }
    MeowzAndroidScaffold(title = state.name, navigationIcon = { BackButton(onBack) }) { padding ->
        ProxyDetailScreen(
            state = state, contentPadding = padding, onTest = viewModel::test,
            onRetryDescription = viewModel::retryDescription,
            adaptiveAction = {
                if (route.adaptiveGroup != null && groupViewModel != null) {
                    AdaptiveMemberProbe(route.adaptiveGroup, route.name, state.connected, groupViewModel)
                }
            },
        )
    }
}

@Composable
private fun AdaptiveMemberProbe(group: String, member: String, connected: Boolean, model: ProxyGroupsViewModel) {
    val testing by model.deepTesting.collectAsStateWithLifecycle()
    val cancelling by model.deepCancelling.collectAsStateWithLifecycle()
    val results by model.deepResults.collectAsStateWithLifecycle()
    val error by model.deepError.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { model.stopTests() }
    AdaptiveMemberProbeAction(
        member = member,
        enabled = connected,
        testing = testing,
        cancelling = cancelling,
        results = results,
        failed = error,
        onDismissResult = model::dismissDeepResult,
        onCancel = { model.onCancelDeepTest(group) },
        onConfirm = { download, upload, apply -> model.onDeepTest(group, member, download, upload, apply) },
    )
}

@Composable
private fun UtilityRoute(
    onTraffic: () -> Unit,
    onConnections: () -> Unit,
    onLogs: () -> Unit,
    onDns: () -> Unit,
    onStatistics: () -> Unit,
    onLogbook: () -> Unit,
    onFaultDiagnostics: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val vpnState by AppGraph.vpn.state.collectAsStateWithLifecycle()

    MeowzAndroidScaffold(title = stringResource(R.string.utility_title), bottomBar = bottomBar) { padding ->
        UtilityScreen(
            engineOnline = vpnState == BaseService.State.Connected,
            contentPadding = padding,
            onConnections = onConnections,
            onDns = onDns,
            onTraffic = onTraffic,
            onStatistics = onStatistics,
            onLogs = onLogs,
            onLogbook = onLogbook,
            onFaultDiagnostics = onFaultDiagnostics,
        )
    }
}

/**
 * Data usage, then the traffic ledger. The ledger is cleared from here
 * only: it is one store, and a narrowed page offering it would read as
 * clearing just that row.
 */
@Composable
private fun TrafficRoute(route: Dest.Traffic, onOpen: (Dest.TrafficDetails) -> Unit, onBack: () -> Unit) {
    val viewModel: io.github.bryanheby.meowz.android.ui.screens.traffic.TrafficViewModel =
        viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val details = viewModel { AppGraph.trafficDetails(Dest.TrafficDetails(by = route.by ?: TrafficGroup.Host.name)) }
    val detailsState by details.uiState.collectAsStateWithLifecycle()

    MeowzAndroidScaffold(
        title = stringResource(R.string.traffic_title),
        navigationIcon = { BackButton(onBack) },
        actions = { TrafficDetailsActions(onClear = details::clear) },
    ) { padding ->
        io.github.bryanheby.meowz.android.ui.screens.traffic.TrafficScreen(
            state = state,
            details = detailsState,
            appIcon = AppGraph.installedApps::icon,
            contentPadding = padding,
            onPeriodChange = details::onPeriodChange,
            onGroupChange = details::onGroupChange,
            onOpen = { group, row -> trafficDrillDown(details.filter, detailsState.period, group, row.name)?.let(onOpen) },
        )
    }
}

/** The traffic ledger narrowed to the rows picked on the pages before, named after the last. */
@Composable
private fun TrafficDetailsRoute(
    route: Dest.TrafficDetails,
    onOpen: (Dest.TrafficDetails) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel = viewModel { AppGraph.trafficDetails(route) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val filter = viewModel.filter
    val opened = TrafficGroup.entries.firstOrNull { it.name == route.opened }
    val title = opened
        ?.let { group -> filter.valueOf(group)?.let { name -> trafficRowName(group, name, state.appLabels) } }
        ?: stringResource(R.string.traffic_details_title)

    MeowzAndroidScaffold(title = title, navigationIcon = { BackButton(onBack) }) { padding ->
        TrafficDetailsScreen(
            state = state,
            appIcon = AppGraph.installedApps::icon,
            contentPadding = padding,
            onPeriodChange = viewModel::onPeriodChange,
            onGroupChange = viewModel::onGroupChange,
            onOpen = { group, row -> trafficDrillDown(filter, state.period, group, row.name)?.let(onOpen) },
            filter = filter,
            opened = opened,
        )
    }
}

@Composable
private fun SettingsRoute(
    snackbarHost: SnackbarHostState,
    onPerAppProxy: () -> Unit,
    onConfigurationOverride: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val viewModel: SettingsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val vpnLifecycle by AppGraph.vpn.lifecycle.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val upToDateFmt = stringResource(R.string.settings_update_latest)
    val checkFailedFmt = stringResource(R.string.settings_update_failed)
    val notificationFailed = stringResource(R.string.settings_vpn_notification_failed)
    val bootFailed = stringResource(R.string.settings_boot_save_failed)
    val noApp = stringResource(R.string.settings_update_no_app)

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            val message = when (event) {
                is SettingsEvent.UpToDate -> String.format(upToDateFmt, event.version)
                is SettingsEvent.UpdateCheckFailed -> String.format(checkFailedFmt, event.reason)
                SettingsEvent.NotificationPreferenceFailed -> notificationFailed
                SettingsEvent.BootPreferenceFailed -> bootFailed
            }
            snackbarHost.showSnackbar(message)
        }
    }

    MeowzAndroidScaffold(title = stringResource(R.string.settings_title), bottomBar = bottomBar) { padding ->
        SettingsScreen(
            state = state,
            contentPadding = padding,
            tunAddresses = vpnLifecycle.tunAddresses,
            onPerAppProxy = onPerAppProxy,
            onShowExitIpChange = viewModel::onShowExitIpChange,
            onConfigurationOverride = onConfigurationOverride,
            onStartOnBootChange = viewModel::onStartOnBootChange,
            onVpnNotificationDetailsChange = viewModel::onVpnNotificationDetailsChange,
            onSystemVpnNotificationSettings = {
                val intent = if (android.os.Build.VERSION.SDK_INT >= 26) {
                    ServiceNotification.ensureChannel(context)
                    android.content.Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, ServiceNotification.CHANNEL_ID)
                } else {
                    android.content.Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.fromParts("package", context.packageName, null))
                }
                if (runCatching { context.startActivity(intent) }.isFailure) {
                    scope.launch { snackbarHost.showSnackbar(noApp) }
                }
            },
            onThemeModeChange = viewModel::onThemeModeChange,
            onPrivacyPolicy = {
                if (!context.openUrl("https://bryanheby.github.io/meowz-android/privacy-policy.html")) {
                    scope.launch { snackbarHost.showSnackbar(noApp) }
                }
            },
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun PerAppProxyRoute(snackbarHost: SnackbarHostState, onBack: () -> Unit) {
    val viewModel: PerAppProxyViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onResume() }
    val context = LocalContext.current
    val clipboardText = rememberClipboardText()

    val saveFailed = stringResource(R.string.perapp_save_failed)
    val importedFmt = stringResource(R.string.perapp_imported)
    val importInvalid = stringResource(R.string.perapp_import_invalid)
    val importNoMatches = stringResource(R.string.perapp_import_no_matches)
    LaunchedEffect(viewModel, saveFailed, importedFmt, importInvalid, importNoMatches) {
        viewModel.events.collect { event ->
            val message = when (event) {
                is PerAppProxyViewModel.PerAppEvent.SaveFailed -> saveFailed
                is PerAppProxyViewModel.PerAppEvent.Imported ->
                    String.format(importedFmt, event.applied, event.skipped)
                is PerAppProxyViewModel.PerAppEvent.ImportInvalid -> importInvalid
                is PerAppProxyViewModel.PerAppEvent.ImportNoMatches ->
                    String.format(importNoMatches, event.count)
            }
            snackbarHost.showSnackbar(message)
        }
    }

    MeowzAndroidScaffold(
        title = stringResource(R.string.perapp_title),
        navigationIcon = { BackButton(onBack) },
        actions = {
            AppPickerMenu(
                state = state,
                onBulkSelection = viewModel::onBulkSelection,
                onToggleSystemApps = viewModel::onToggleSystemApps,
                onExport = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, viewModel.exportText())
                    }
                    context.startActivity(Intent.createChooser(send, null))
                },
                onImport = { viewModel.importText(clipboardText()) },
            )
            IconButton(
                onClick = { viewModel.save(onBack) },
                enabled = !state.loading,
            ) {
                Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.common_save))
            }
        },
    ) { padding ->
        PerAppProxyScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onModeChange = viewModel::onModeChange,
            onToggleApp = viewModel::onToggleApp,
            iconLoader = viewModel::icon,
        )
    }
    SnackbarHost(snackbarHost)
}

/**
 * The YAML editor, or a viewer for a subscription's read-only config. From
 * the viewer, "Create a copy" hands the copy's id and a snackbar message to
 * [onOpenCopy], which opens the copy for editing in its place.
 */
@Composable
private fun YamlEditorRoute(
    snackbarHost: SnackbarHostState,
    onOpenCopy: (copyId: Long, notice: String) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel: YamlEditorViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val initialText by viewModel.initialText.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val dirty by viewModel.dirty.collectAsStateWithLifecycle()
    val canRevert by viewModel.canRevert.collectAsStateWithLifecycle()
    val readOnly by viewModel.readOnly.collectAsStateWithLifecycle()
    val name by viewModel.profileName.collectAsStateWithLifecycle()
    val handle = rememberSoraEditorHandle()
    val scope = rememberCoroutineScope()
    val revertedMessage = stringResource(R.string.yaml_reverted)
    val savedMessage = stringResource(R.string.yaml_saved)
    val nameOfCopy = copyName(stringResource(R.string.subs_copy_name, name))
    val duplicatedFmt = stringResource(R.string.subs_duplicated)
    var confirmRevert by remember { mutableStateOf(false) }

    MeowzAndroidScaffold(
        title = name,
        navigationIcon = { BackButton(onBack) },
        actions = {
            YamlEditorActions(
                dirty = dirty,
                valid = error == null,
                canRevert = canRevert,
                readOnly = readOnly,
                onRevert = { confirmRevert = true },
                onSave = {
                    viewModel.save(handle.text()) {
                        scope.launch { snackbarHost.showSnackbar(savedMessage) }
                    }
                },
            )
        },
    ) { padding ->
        YamlEditorScreen(
            initialText = initialText,
            error = error,
            dirty = dirty,
            canRevert = canRevert,
            readOnly = readOnly,
            contentPadding = padding,
            onEdit = viewModel::onEdit,
            onRequestSave = { viewModel.save(it) {} },
            onRequestRevert = {
                viewModel.revert { reverted ->
                    handle.setText(reverted)
                    scope.launch { snackbarHost.showSnackbar(revertedMessage) }
                }
            },
            onDuplicate = {
                viewModel.duplicate(nameOfCopy) { copyId ->
                    onOpenCopy(copyId, String.format(duplicatedFmt, nameOfCopy))
                }
            },
            confirmRevert = confirmRevert,
            onDismissRevert = { confirmRevert = false },
            onNavigateBack = onBack,
            handle = handle,
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun ConnectionsRoute(snackbarHost: SnackbarHostState, onOpen: (id: String) -> Unit, onBack: () -> Unit) {
    val viewModel: ConnectionsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ControllerActionNotice(viewModel.closeFailed, R.string.connections_close_failed, snackbarHost)

    MeowzAndroidScaffold(
        title = stringResource(R.string.connections_title),
        navigationIcon = { BackButton(onBack) },
        actions = {
            ConnectionsActions(
                hasActive = state.hasActive && state.status == ControllerStatus.Ready,
                hasClosed = state.hasClosed,
                onCloseAll = viewModel::closeAll,
                onClearClosed = viewModel::clearClosed,
            )
        },
    ) { padding ->
        ConnectionsScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onOpen = onOpen,
            onRetry = viewModel::retry,
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun ConnectionDetailRoute(
    snackbarHost: SnackbarHostState,
    onOpenRule: (index: Int, runId: String) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel: ConnectionDetailViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ControllerActionNotice(viewModel.closeFailed, R.string.connections_close_failed, snackbarHost)

    MeowzAndroidScaffold(
        title = stringResource(R.string.connection_detail_title),
        navigationIcon = { BackButton(onBack) },
        actions = {
            // Closing a connection lives here, not on its row in the list.
            if (state.active && state.status == ControllerStatus.Ready) {
                var menuOpen by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("connection_detail_menu")) {
                        Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.common_more_options))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.connection_detail_close),
                                    color = MaterialTheme.meowzAndroid.danger,
                                )
                            },
                            onClick = {
                                menuOpen = false
                                viewModel.close()
                            },
                            modifier = Modifier.testTag("connection_detail_close"),
                        )
                    }
                }
            }
        },
    ) { padding ->
        ConnectionDetailScreen(
            state = state,
            contentPadding = padding,
            onOpenRule = { index -> state.ruleRunId?.let { onOpenRule(index, it) } },
            onRetry = viewModel::retry,
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun RulesRoute(onBack: () -> Unit) {
    val viewModel: RulesViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowzAndroidScaffold(
        title = if (state.rules.isEmpty()) {
            stringResource(R.string.rules_title)
        } else {
            pluralStringResource(R.plurals.rules_count, state.rules.size, state.rules.size)
        },
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        RulesScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onRetry = viewModel::load,
        )
    }
}

@Composable
private fun ProxyServersRoute(
    snackbarHost: SnackbarHostState,
    onBack: () -> Unit,
    onEditProfile: (Long, String) -> Unit,
) {
    val viewModel: ProxyServersViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.stopProbes() }
    ControllerActionNotice(viewModel.probeFailed, R.string.proxy_detail_failed, snackbarHost)

    MeowzAndroidScaffold(
        title = stringResource(R.string.proxy_servers_title),
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        ProxyServersScreen(
            state = state,
            contentPadding = padding,
            onRetry = viewModel::load,
            onQueryChange = viewModel::setQuery,
            onHealthCheck = viewModel::healthCheck,
            onTestNode = viewModel::testNode,
            onEditProfile = onEditProfile,
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun ProxyEditRoute(onBack: () -> Unit) {
    val viewModel: ProxyEditViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var confirmDiscard by remember { mutableStateOf(false) }

    fun requestBack() {
        if (state.dirty) confirmDiscard = true else onBack()
    }

    BackHandler(enabled = state.dirty) { confirmDiscard = true }

    MeowzAndroidScaffold(
        title = state.name,
        navigationIcon = { BackButton(::requestBack) },
        actions = {
            IconButton(
                onClick = { viewModel.save(onBack) },
                enabled = state.dirty && !state.saving,
                modifier = Modifier.testTag("proxy_edit_save"),
            ) {
                Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.common_save))
            }
        },
    ) { padding ->
        ProxyEditScreen(
            state = state,
            contentPadding = padding,
            onChange = viewModel::update,
        )
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.proxy_edit_discard_changes)) },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; onBack() }) {
                    Text(stringResource(R.string.common_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun LogsRoute(onBack: () -> Unit) {
    val viewModel: LogsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var autoScroll by rememberSaveable { mutableStateOf(true) }

    MeowzAndroidScaffold(
        title = stringResource(R.string.logs_title),
        navigationIcon = { BackButton(onBack) },
        actions = { LogsActions(autoScroll) { autoScroll = !autoScroll } },
    ) { padding ->
        LogsScreen(state = state, onRetry = viewModel::retry, autoScroll = autoScroll, contentPadding = padding)
    }
}

@Composable
private fun DnsRoute(onBack: () -> Unit) {
    val viewModel: DnsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowzAndroidScaffold(
        title = if (state.results.isEmpty()) {
            stringResource(R.string.dns_title)
        } else {
            stringResource(R.string.dns_title_count, state.results.size)
        },
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        DnsScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onClearCache = viewModel::onClearCache,
        )
    }
}

@Composable
private fun LogbookRoute(onBack: () -> Unit) {
    val viewModel: LogbookViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowzAndroidScaffold(
        title = stringResource(R.string.logbook_title),
        navigationIcon = { BackButton(onBack) },
        actions = { LogbookActions(kind = state.kind, onKindChange = viewModel::onKindChange) },
    ) { padding ->
        LogbookScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onLoadMore = viewModel::loadMore,
        )
    }
}

@Composable
private fun StatisticsRoute(onBack: () -> Unit) {
    val viewModel: StatisticsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowzAndroidScaffold(
        title = stringResource(R.string.statistics_title),
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        StatisticsScreen(state = state, contentPadding = padding)
    }
}

@Composable
internal fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.common_back),
        )
    }
}
