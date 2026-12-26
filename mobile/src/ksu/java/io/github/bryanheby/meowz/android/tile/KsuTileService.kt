package io.github.bryanheby.meowz.android.tile

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.StringRes
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import io.github.bryanheby.meowz.android.AppGraph
import io.github.bryanheby.meowz.android.MainActivity
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.ui.titleRes
import io.github.bryanheby.meowz.android.vpn.ServiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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

internal data class KsuTileStatus(
    val daemon: KsuDaemonSnapshot,
    val state: ServiceState,
    val pendingStart: Boolean?,
) {
    private val reachable get() = daemon.connectionStatus == KsuConnectionStatus.Connected

    fun look(): KsuTileLook {
        if (reachable && pendingStart != false) {
            daemon.startupPhase.titleRes()?.let {
                return KsuTileLook(if (daemon.startupPhase.waiting) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE, it)
            }
        }
        if (reachable && daemon.pendingCleanup.isNotEmpty()) {
            return KsuTileLook(Tile.STATE_INACTIVE, R.string.ksu_cleanup_pending)
        }
        val displayState = when (pendingStart) {
            true -> ServiceState.Connecting
            false -> ServiceState.Stopping
            null -> state
        }
        return ksuTileLook(reachable, displayState, daemon.actualMode)
    }

    fun tap(listHasSelected: Boolean): KsuTileTap {
        if (!reachable) return KsuTileTap.OpenApp
        if (daemon.pendingCleanup.isNotEmpty()) return KsuTileTap.Stop
        // Toggle the last queued intent, even when the Home screen submitted
        // it and the corresponding daemon reply has not arrived yet.
        val target = when (pendingStart) {
            true -> ServiceState.Connected
            false -> ServiceState.Stopped
            null -> state
        }
        return ksuTileTap(reachable, target, daemon.selectedProfileId != null || listHasSelected)
    }
}

/** Shares the application queue and daemon readbacks with the Home screen. */
class KsuTileService : TileService() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val backend get() = AppGraph.backend
    private val control get() = checkNotNull(backend.ksuControl)
    private var listening: Job? = null
    private var listHasSelected = false

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            launch {
                // Legacy daemons can omit selectedProfileId from /status.
                backend.profiles.observeSelected().collect { listHasSelected = it != null }
            }
            combine(control.snapshot, backend.runtime.state, control.pendingStart) { daemon, state, pending ->
                KsuTileStatus(daemon, state, pending).look()
            }.distinctUntilChanged().collect(::render)
        }
        // The Activity owns bind/unbind and traffic observation.
        backend.runtime.refresh()
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val runtime = backend.runtime
        // Read synchronously so a second tap cannot race the render collector.
        val status = KsuTileStatus(control.snapshot.value, runtime.state.value, control.pendingStart.value)
        when (status.tap(listHasSelected)) {
            KsuTileTap.Stop -> {
                val binding = runtime.lifecycle.value.binding
                val stop = Runnable {
                    if (runtime.lifecycle.value.binding == binding) toggle(start = false)
                }
                if (isSecure) unlockAndRun(stop) else stop.run()
            }
            KsuTileTap.Start -> toggle(start = true)
            KsuTileTap.OpenApp -> openApp()
            KsuTileTap.Ignore -> Unit
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun toggle(start: Boolean) {
        scope.launch {
            val runtime = backend.runtime
            val error = if (start) runtime.connect(applicationContext) else runtime.disconnect(applicationContext)
            if (error != null) Timber.w("KSU tile transition failed")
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
