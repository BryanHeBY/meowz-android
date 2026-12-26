package io.github.bryanheby.meowz.android.tile

import android.service.quicksettings.Tile
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.contract.KsuStartupPhase
import io.github.bryanheby.meowz.android.ui.ksuStartReasonRes
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.nav.TABS
import io.github.bryanheby.meowz.android.vpn.ServiceState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KsuManifestAndTileTest {

    @Test
    fun `ksu manifest declares KsuTileService and omits VPN, boot, and notification entries`() {
        val manifest = File("src/ksu/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("KsuTileService"))
        assertFalse(manifest.contains("VpnService"))
        assertFalse(manifest.contains(":vpn"))
        assertFalse(manifest.contains("BootReceiver"))
        assertFalse(manifest.contains("TileConnectActivity"))
        assertFalse(manifest.contains("POST_NOTIFICATIONS"))
        assertFalse(manifest.contains("RECEIVE_BOOT_COMPLETED"))
        assertFalse(manifest.contains("FOREGROUND_SERVICE"))
    }

    @Test
    fun `ksu edition exposes exactly four tabs without ZeroTier or RustTier`() {
        assertEquals(4, TABS.size)
        assertEquals(
            listOf(Dest.Home, Dest.ProxyGroups, Dest.Utility, Dest.Settings),
            TABS.map { it.dest },
        )
        assertTrue(TABS.none { it.testTag == "tab_zerotier" })
    }

    @Test
    fun `ksuTileLook reflects daemon reachability, state, and active proxy mode`() {
        assertEquals(
            KsuTileLook(Tile.STATE_UNAVAILABLE, R.string.ksu_tile_daemon_offline),
            ksuTileLook(daemonReachable = false, state = ServiceState.Connected, actualMode = KsuProxyMode.TPROXY),
        )
        assertEquals(
            KsuTileLook(Tile.STATE_ACTIVE, R.string.ksu_tile_connected_tproxy),
            ksuTileLook(true, ServiceState.Connected, KsuProxyMode.TPROXY),
        )
        assertEquals(
            KsuTileLook(Tile.STATE_ACTIVE, R.string.ksu_tile_connected_tun),
            ksuTileLook(true, ServiceState.Connected, KsuProxyMode.TUN),
        )
        assertEquals(
            KsuTileLook(Tile.STATE_ACTIVE, R.string.ksu_tile_connected_system_proxy),
            ksuTileLook(true, ServiceState.Connected, KsuProxyMode.SYSTEM_PROXY),
        )
        assertEquals(
            KsuTileLook(Tile.STATE_ACTIVE, R.string.home_connecting),
            ksuTileLook(true, ServiceState.Connecting, null),
        )
        assertEquals(
            KsuTileLook(Tile.STATE_INACTIVE, R.string.home_disconnecting),
            ksuTileLook(true, ServiceState.Stopping, null),
        )
        assertEquals(
            KsuTileLook(Tile.STATE_INACTIVE, R.string.home_disconnected),
            ksuTileLook(true, ServiceState.Stopped, null),
        )
    }

    @Test
    fun `ksuTileTap routes offline or missing profile taps to the app`() {
        assertEquals(KsuTileTap.OpenApp, ksuTileTap(daemonReachable = false, state = ServiceState.Stopped, hasSelectedProfile = true))
        assertEquals(KsuTileTap.OpenApp, ksuTileTap(daemonReachable = true, state = ServiceState.Stopped, hasSelectedProfile = false))
        assertEquals(KsuTileTap.Start, ksuTileTap(daemonReachable = true, state = ServiceState.Stopped, hasSelectedProfile = true))
        assertEquals(KsuTileTap.Stop, ksuTileTap(daemonReachable = true, state = ServiceState.Connected, hasSelectedProfile = true))
        assertEquals(KsuTileTap.Stop, ksuTileTap(daemonReachable = true, state = ServiceState.Connecting, hasSelectedProfile = true))
        assertEquals(KsuTileTap.Ignore, ksuTileTap(daemonReachable = true, state = ServiceState.Stopping, hasSelectedProfile = true))
    }

    private val online = KsuDaemonSnapshot(connectionStatus = KsuConnectionStatus.Connected)

    @Test
    fun `startup subtitle follows retry status and tap cancels even before a profile is loaded`() {
        for ((phase, label) in mapOf(
            KsuStartupPhase.WAITING_NETWORK to R.string.ksu_start_waiting,
            KsuStartupPhase.RETRYING to R.string.ksu_start_retrying,
        )) {
            val status = KsuTileStatus(online.copy(startupPhase = phase), ServiceState.Connecting, null)
            assertEquals(label, status.look().subtitle)
            assertEquals(KsuTileTap.Stop, status.tap(false))
            assertEquals(R.string.home_disconnecting, status.copy(pendingStart = false).look().subtitle)
        }
        val stopped = KsuTileStatus(online.copy(startupPhase = KsuStartupPhase.FAILED), ServiceState.Stopped, null)
        assertEquals(KsuTileLook(Tile.STATE_INACTIVE, R.string.ksu_start_failed), stopped.look())
        val blocked = stopped.copy(daemon = online.copy(startupPhase = KsuStartupPhase.RECOVERY_BLOCKED))
        assertEquals(R.string.ksu_start_blocked, blocked.look().subtitle)
        assertEquals(R.string.ksu_reason_network_changed, ksuStartReasonRes("network_changed"))
        assertEquals(R.string.ksu_reason_subscription, ksuStartReasonRes("subscription_invalid"))
        assertEquals(null, ksuStartReasonRes("https://example.invalid/?key=unknown"))
    }

    @Test
    fun `stopped daemon uses selectedProfileId with legacy list fallback`() {
        val stopped = KsuTileStatus(online, ServiceState.Stopped, pendingStart = null)
        assertEquals(KsuTileTap.OpenApp, stopped.tap(listHasSelected = false))
        assertEquals(KsuTileTap.Start, stopped.tap(listHasSelected = true))
        val selected = stopped.copy(daemon = online.copy(selectedProfileId = 3L))
        assertEquals(KsuTileTap.Start, selected.tap(listHasSelected = false))
    }

    @Test
    fun `opposing taps follow shared requests before daemon state catches up`() {
        val daemon = online.copy(selectedProfileId = 3L)
        for (state in listOf(ServiceState.Connected, ServiceState.Stopped, ServiceState.Stopping)) {
            val starting = KsuTileStatus(daemon, state, pendingStart = true)
            assertEquals(R.string.home_connecting, starting.look().subtitle)
            assertEquals(KsuTileTap.Stop, starting.tap(false))
            val stopping = starting.copy(pendingStart = false)
            assertEquals(R.string.home_disconnecting, stopping.look().subtitle)
            assertEquals(KsuTileTap.Start, stopping.tap(false))
        }
    }

    @Test
    fun `pending cleanup shows a warning and retries stop even without a profile`() {
        val daemon = online.copy(pendingCleanup = listOf("tun"))
        val status = KsuTileStatus(daemon, ServiceState.Stopped, pendingStart = null)
        assertEquals(KsuTileLook(Tile.STATE_INACTIVE, R.string.ksu_cleanup_pending), status.look())
        assertEquals(KsuTileTap.Stop, status.tap(false))
        assertEquals(KsuTileTap.Stop, status.tap(true))
        val offline = status.copy(daemon = daemon.copy(connectionStatus = KsuConnectionStatus.Unknown))
        assertEquals(R.string.ksu_tile_daemon_offline, offline.look().subtitle)
        assertEquals(KsuTileTap.OpenApp, offline.tap(true))
    }
}
