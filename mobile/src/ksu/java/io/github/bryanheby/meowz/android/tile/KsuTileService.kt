package io.github.bryanheby.meowz.android.tile

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.StringRes
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import io.github.bryanheby.meowz.android.MainActivity
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.ksu.KsuDaemonClient
import io.github.bryanheby.meowz.android.ksu.KsuStatusResponse
import io.github.bryanheby.meowz.android.ksu.KsuLocalPrefs
import io.github.bryanheby.meowz.android.ksu.createKsuOkHttpClient
import io.github.bryanheby.meowz.android.vpn.ServiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

internal data class KsuTileLook(
    val tileState: Int,
    @StringRes val subtitle: Int,
)

internal enum class KsuTileTap { Start, Stop, OpenApp, Ignore }

internal fun ksuTileLook(
    daemonReachable: Boolean,
    state: ServiceState,
    actualMode: KsuProxyMode?,
): KsuTileLook {
    if (!daemonReachable) {
        return KsuTileLook(Tile.STATE_UNAVAILABLE, R.string.ksu_tile_daemon_offline)
    }
    return when (state) {
        ServiceState.Connected -> {
            val subtitle = when (actualMode) {
                KsuProxyMode.TPROXY -> R.string.ksu_tile_connected_tproxy
                KsuProxyMode.TUN -> R.string.ksu_tile_connected_tun
                KsuProxyMode.SYSTEM_PROXY -> R.string.ksu_tile_connected_system_proxy
                null -> R.string.home_connected
            }
            KsuTileLook(Tile.STATE_ACTIVE, subtitle)
        }
        ServiceState.Connecting -> KsuTileLook(Tile.STATE_ACTIVE, R.string.home_connecting)
        ServiceState.Stopping -> KsuTileLook(Tile.STATE_INACTIVE, R.string.home_disconnecting)
        ServiceState.Stopped, ServiceState.Idle -> KsuTileLook(Tile.STATE_INACTIVE, R.string.home_disconnected)
    }
}

internal fun ksuTileTap(
    daemonReachable: Boolean,
    state: ServiceState,
    hasSelectedProfile: Boolean,
): KsuTileTap = when {
    !daemonReachable -> KsuTileTap.OpenApp
    state == ServiceState.Connected || state == ServiceState.Connecting -> KsuTileTap.Stop
    state == ServiceState.Stopping -> KsuTileTap.Ignore
    !hasSelectedProfile -> KsuTileTap.OpenApp
    else -> KsuTileTap.Start
}

internal suspend fun ksuHasSelectedProfile(
    status: KsuStatusResponse,
    fallbackListHasSelected: suspend () -> Boolean,
): Boolean = if (status.selectedProfileId != null) {
    true
} else {
    runCatching { fallbackListHasSelected() }.getOrDefault(false)
}

/**
 * Main-process Quick Settings toggle for the KernelSU daemon.
 * Zero VpnService, zero VPN consent dialog, zero persistent notification.
 */
class KsuTileService : TileService() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    @Volatile private var lastReachable = false
    @Volatile private var lastState = ServiceState.Idle
    @Volatile private var lastHasProfile = false

    private fun client(): KsuDaemonClient {
        val socketPath = KsuLocalPrefs(this).socketPath
        return KsuDaemonClient(clientProvider = { createKsuOkHttpClient(socketPath) })
    }

    override fun onStartListening() {
        super.onStartListening()
        scope.launch { refreshAndRender() }
    }

    override fun onClick() {
        super.onClick()
        when (ksuTileTap(lastReachable, lastState, lastHasProfile)) {
            KsuTileTap.Stop -> if (isSecure) unlockAndRun { stopDaemonRuntime() } else stopDaemonRuntime()
            KsuTileTap.Start -> startDaemonRuntime()
            KsuTileTap.OpenApp -> openApp()
            KsuTileTap.Ignore -> Unit
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun refreshAndRender() {
        try {
            val status = client().status()
            val state = status.runtime.toServiceState()
            val mode = status.runtime.actualMode?.let(KsuProxyMode::fromWire)
            lastReachable = true
            lastState = state
            lastHasProfile = ksuHasSelectedProfile(status) {
                client().listProfiles().any { it.selected }
            }
            render(ksuTileLook(true, state, mode))
        } catch (e: Exception) {
            Timber.d(e, "KsuTileService status check failed")
            lastReachable = false
            lastState = ServiceState.Idle
            render(ksuTileLook(false, ServiceState.Idle, null))
        }
    }

    private fun startDaemonRuntime() {
        render(KsuTileLook(Tile.STATE_ACTIVE, R.string.home_connecting))
        scope.launch {
            runCatching { client().startRuntime() }
                .onFailure { Timber.w(it, "KsuTileService start failed") }
            refreshAndRender()
        }
    }

    private fun stopDaemonRuntime() {
        render(KsuTileLook(Tile.STATE_INACTIVE, R.string.home_disconnecting))
        scope.launch {
            runCatching { client().stopRuntime() }
                .onFailure { Timber.w(it, "KsuTileService stop failed") }
            refreshAndRender()
        }
    }

    private fun render(look: KsuTileLook) {
        val tile = qsTile ?: return
        tile.state = look.tileState
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(look.subtitle)
        }
        tile.updateTile()
    }

    private fun openApp() {
        val intent = Intent.makeMainActivity(ComponentName(this, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        TileServiceCompat.startActivityAndCollapse(
            this,
            PendingIntentActivityWrapper(this, 0, intent, 0, false),
        )
    }
}
