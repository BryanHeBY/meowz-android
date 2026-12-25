package io.github.bryanheby.meowz.android.tile

import android.service.quicksettings.Tile
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.ksu.KsuRuntimeDto
import io.github.bryanheby.meowz.android.ksu.KsuStatusResponse
import io.github.bryanheby.meowz.android.ui.nav.Dest
import io.github.bryanheby.meowz.android.ui.nav.TABS
import io.github.bryanheby.meowz.android.vpn.ServiceState
import java.io.File
import kotlinx.coroutines.runBlocking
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

    @Test
    fun `ksuHasSelectedProfile works when stopped, after switching, or after deleting all profiles`() = runBlocking {
        // First start: stopped with no runtime profileId, but daemon selected a profile.
        val stoppedSelected = KsuStatusResponse(selectedProfileId = 3L, runtime = KsuRuntimeDto(state = "stopped", profileId = null))
        assertTrue(ksuHasSelectedProfile(stoppedSelected) { false })

        // Stopped after deleting all profiles: no selectedProfileId and empty profile list.
        val noneSelected = KsuStatusResponse(selectedProfileId = null, runtime = KsuRuntimeDto(state = "stopped", profileId = 3L))
        assertFalse(ksuHasSelectedProfile(noneSelected) { false })

        // Older daemon omitting selectedProfileId falls back to listing profiles.
        val oldDaemon = KsuStatusResponse(selectedProfileId = null, runtime = KsuRuntimeDto(state = "stopped"))
        assertTrue(ksuHasSelectedProfile(oldDaemon) { true })
    }
}
