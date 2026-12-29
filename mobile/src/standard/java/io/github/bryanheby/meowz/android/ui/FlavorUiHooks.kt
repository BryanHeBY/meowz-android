package io.github.bryanheby.meowz.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.BuildConfig
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.StandardMeowzBackend
import io.github.bryanheby.meowz.android.bg.ServiceNotification
import io.github.bryanheby.meowz.android.bg.VpnService
import io.github.bryanheby.meowz.android.preference.VpnNotificationStore
import io.github.bryanheby.meowz.android.ui.components.GlassCard
import io.github.bryanheby.meowz.android.ui.components.NavRow
import io.github.bryanheby.meowz.android.ui.components.SectionHeader
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.nav.MeowzRustTierHost
import io.github.bryanheby.meowz.android.ui.nav.ObserveMeowzRustTier
import io.github.bryanheby.meowz.android.ui.nav.RustTierUiDestination
import io.github.bryanheby.meowz.android.ui.nav.TabDestination
import io.github.bryanheby.meowz.android.ui.nav.ZeroTierUi
import io.github.bryanheby.meowz.android.ui.screens.home.HomeUiState
import io.github.bryanheby.meowz.android.ui.screens.home.LegacyRustTierSummary
import io.github.bryanheby.meowz.android.ui.theme.LocalMeowzAndroidColors
import io.github.bryanheby.meowz.android.ui.theme.MeowzAndroidDarkColors
import io.github.bryanheby.meowz.android.ui.theme.MeowzRustTierTheme
import io.github.bryanheby.meowz.android.ui.theme.meowzAndroid
import io.github.bryanheby.meowz.android.ui.util.rememberNotificationPermissionRequest
import io.github.bryanheby.meowz.android.utils.Action
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.rusttier.android.ui.RustTierAppScreen
import timber.log.Timber

internal object FlavorUiHooks {
    private val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var rustTierHostInstance: MeowzRustTierHost? = null

    fun rustTierHost(context: Context): MeowzRustTierHost {
        rustTierHostInstance?.let { return it }
        return synchronized(this) {
            rustTierHostInstance ?: run {
                val standard = AppGraph.backend as StandardMeowzBackend
                MeowzRustTierHost(context.applicationContext, standard.vpn, hostScope).also {
                    rustTierHostInstance = it
                }
            }
        }
    }

    @StringRes
    fun appTitleRes(): Int =
        if (BuildConfig.ZEROTIER || BuildConfig.RUSTTIER_PRIVATE_TRIAL) R.string.app_name
        else R.string.app_name_lite

    fun noProxyProfileMessage(context: Context): String =
        context.getString(io.github.bryanheby.meowz.android.core.R.string.vpn_start_select_profile)

    fun extraTabs(): List<TabDestination> = buildList {
        if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) {
            add(TabDestination(RustTierUiDestination, R.string.tab_rusttier, Icons.Filled.Hub, "tab_zerotier"))
        } else {
            ZeroTierUi.tab?.let(::add)
        }
    }

    @get:StringRes
    val forwardingErrorRes: Int?
        get() = ZeroTierUi.forwardingError

    val zeroTierTabDest get() = ZeroTierUi.tab?.dest
    val rustTierTabDest: Dest? get() = if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) RustTierUiDestination else null

    @Composable
    fun ObserveFlavorHost(snackbarHost: SnackbarHostState) {
        val context = LocalContext.current
        if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) {
            val host = rustTierHost(context)
            ObserveMeowzRustTier(host)
            LaunchedEffect(host) {
                host.uiMessages.collect { snackbarHost.showSnackbar(it) }
            }
        }
    }

    fun NavGraphBuilder.registerFlavorRoutes(
        snackbarHost: SnackbarHostState,
        bottomBar: @Composable () -> Unit,
    ) {
        if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) {
            composable<RustTierUiDestination> {
                val context = LocalContext.current
                val host = rustTierHost(context)
                val darkTheme = LocalMeowzAndroidColors.current == MeowzAndroidDarkColors
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                var peerPage by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(host) { host.onTabOpened() }
                DisposableEffect(lifecycle, peerPage, host) {
                    fun sync() = host.onForegroundChanged(
                        visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                        observePeers = peerPage && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    )
                    val observer = LifecycleEventObserver { _, _ -> sync() }
                    lifecycle.addObserver(observer)
                    sync()
                    onDispose {
                        lifecycle.removeObserver(observer)
                        host.onForegroundChanged(visible = false, observePeers = false)
                    }
                }
                Scaffold(
                    modifier = Modifier.fillMaxSize().imePadding(),
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = bottomBar,
                    snackbarHost = { SnackbarHost(snackbarHost) },
                ) { hostPadding ->
                    Box(
                        Modifier.fillMaxSize()
                            .padding(hostPadding)
                            .consumeWindowInsets(hostPadding),
                    ) {
                        MeowzRustTierTheme(darkTheme = darkTheme) {
                            RustTierAppScreen(
                                host = host,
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
        ZeroTierUi.register(this, bottomBar)
    }

    @Composable
    fun rememberConnectAction(onError: (String?) -> Unit): () -> Unit {
        val context = LocalContext.current
        val askForNotifications = rememberNotificationPermissionRequest()
        val startRefused = stringResource(R.string.home_start_refused)
        val permissionDeclined = stringResource(R.string.home_vpn_permission_declined)

        fun startVpn() {
            val started = try {
                VpnService.start(context)
            } catch (e: IllegalStateException) {
                Timber.w(e, "startVpnService refused")
                false
            }
            if (!started) {
                onError(startRefused)
                return
            }
            askForNotifications()
        }

        val vpnPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) startVpn()
            else onError(permissionDeclined)
        }

        return {
            onError(null)
            try {
                val intent = android.net.VpnService.prepare(context)
                if (intent == null) startVpn() else vpnPermission.launch(intent)
            } catch (_: SecurityException) {
                onError(permissionDeclined)
            } catch (_: android.content.ActivityNotFoundException) {
                onError(permissionDeclined)
            }
        }
    }

    fun LazyListScope.addHomeFlavorBanner(
        onOpenZeroTier: () -> Unit,
        onOpenRustTier: (() -> Unit)?,
    ) {
        if (BuildConfig.RUSTTIER_PRIVATE_TRIAL && onOpenRustTier != null) {
            item { LegacyRustTierSummary(onOpen = onOpenRustTier) }
        } else {
            ZeroTierUi.addHomeSummary(this, onOpenZeroTier)
        }
    }

    @Composable
    fun HomeForwardingControls(state: HomeUiState, onToggleProxyForwarding: (Boolean) -> Unit) {
        ZeroTierUi.ForwardingControls(state, onToggleProxyForwarding)
    }

    @Composable
    fun shouldShowTunAddressSettings(): Boolean = true

    @Composable
    fun SettingsFlavorTopSection(snackbarHost: SnackbarHostState) = Unit

    @Composable
    fun MixedListenerHostSettings() = Unit

    fun readVpnNotificationDetails(): Boolean = VpnNotificationStore.default.detailsEnabled()

    fun saveVpnNotificationDetails(context: Context, enabled: Boolean) {
        VpnNotificationStore.default.save(enabled)
        context.sendBroadcast(Intent(Action.NOTIFICATION_CHANGED).setPackage(context.packageName))
    }

    fun openSystemVpnNotificationSettings(context: Context): Boolean {
        val intent = if (android.os.Build.VERSION.SDK_INT >= 26) {
            ServiceNotification.ensureChannel(context)
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, ServiceNotification.CHANNEL_ID)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    @Composable
    fun SettingsVpnNotificationSection(
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        onSystemSettings: () -> Unit,
    ) {
        val colors = MaterialTheme.meowzAndroid
        Spacer(Modifier.height(8.dp))
        SectionHeader(stringResource(R.string.settings_notifications))
        GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
                    .padding(vertical = 4.dp)
                    .testTag("settings_vpn_notification_details"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .background(colors.accent.copy(alpha = 0.10f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Notifications,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(17.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_vpn_notification_details),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.settings_vpn_notification_details_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedText,
                    )
                }
                Switch(checked = checked, onCheckedChange = null)
            }
            HorizontalDivider(color = colors.border)
            NavRow(
                icon = Icons.Filled.Notifications,
                title = stringResource(R.string.settings_vpn_notification_system),
                onClick = onSystemSettings,
            )
        }
    }
}
