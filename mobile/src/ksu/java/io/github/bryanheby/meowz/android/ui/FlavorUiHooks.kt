package io.github.bryanheby.meowz.android.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuLanMode
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.contract.KsuStartupPhase
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.nav.TabDestination
import io.github.bryanheby.meowz.android.ui.screens.home.HomeUiState
import kotlinx.coroutines.launch

internal object FlavorUiHooks {

    @StringRes
    fun appTitleRes(): Int = R.string.app_name_ksu

    fun noProxyProfileMessage(context: Context): String =
        context.getString(R.string.ksu_select_profile)

    fun extraTabs(): List<TabDestination> = emptyList()

    @get:StringRes
    val forwardingErrorRes: Int? = null

    val zeroTierTabDest: Dest? = null
    val rustTierTabDest: Dest? = null

    @Composable
    fun ObserveFlavorHost(snackbarHost: SnackbarHostState) = Unit

    fun NavGraphBuilder.registerFlavorRoutes(
        snackbarHost: SnackbarHostState,
        bottomBar: @Composable () -> Unit,
    ) = Unit

    @Composable
    fun rememberConnectAction(onError: (String?) -> Unit): () -> Unit {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        return {
            onError(null)
            scope.launch {
                val err = AppGraph.backend.runtime.connect(context)
                // Structured startup failures are rendered by the KSU banner.
                // Avoid a second, sticky HTTP error above the current readback.
                val phase = AppGraph.backend.ksuControl?.snapshot?.value?.startupPhase
                if (err != null && (phase == null || phase == KsuStartupPhase.NONE)) onError(err)
            }
        }
    }

    fun LazyListScope.addHomeFlavorBanner(
        onOpenZeroTier: () -> Unit,
        onOpenRustTier: (() -> Unit)?,
    ) {
        item { KsuHomeBanner() }
    }

    @Composable
    fun HomeForwardingControls(state: HomeUiState, onToggleProxyForwarding: (Boolean) -> Unit) = Unit

    @Composable
    fun shouldShowTunAddressSettings(): Boolean {
        val control = AppGraph.backend.ksuControl ?: return false
        val snapshot by control.snapshot.collectAsStateWithLifecycle()
        return snapshot.desiredMode == KsuProxyMode.TUN || snapshot.actualMode == KsuProxyMode.TUN
    }

    @Composable
    fun SettingsFlavorTopSection(snackbarHost: SnackbarHostState) {
        KsuSettingsDaemonSection(snackbarHost)
    }

    @Composable
    fun MixedListenerHostSettings() {
        val control = AppGraph.backend.ksuControl ?: return
        val snapshot by control.snapshot.collectAsStateWithLifecycle()
        if (snapshot.lan != null) KsuLanSettings(control, modes = listOf(KsuLanMode.EXPLICIT))
    }

    fun readVpnNotificationDetails(): Boolean = false

    fun saveVpnNotificationDetails(context: Context, enabled: Boolean) = Unit

    fun openSystemVpnNotificationSettings(context: Context): Boolean = false

    @Composable
    fun SettingsVpnNotificationSection(
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        onSystemSettings: () -> Unit,
    ) = Unit
}
