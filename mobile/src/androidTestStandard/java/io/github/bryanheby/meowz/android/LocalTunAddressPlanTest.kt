package io.github.bryanheby.meowz.android

import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.runBlocking
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.bg.VpnService
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.database.PrivateDatabase
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.preference.TunAddressStore
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Explicitly opt in on a disposable emulator, in either mode with
 * -e tunAddressPlanSupported true|false. Pregrant the test VPN Android's
 * normal consent (ACTIVATE_VPN app-op) only on that emulator.
 */
class LocalTunAddressPlanTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun persistedPreferenceFollowsTheCoreCapabilityAndNeverMisreportsTheAttachedVpn() {
        val expectedCapability = InstrumentationRegistry.getArguments()
            .getString("tunAddressPlanSupported")?.toBooleanStrictOrNull()
        assumeTrue(expectedCapability != null && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val supportsCustom = checkNotNull(expectedCapability)
        val context = compose.activity.applicationContext
        assertEquals(supportsCustom, MeowzAndroidCore.tunAddressPlanSupported)
        assertNull("Test emulator must explicitly consent to the fixture VPN", android.net.VpnService.prepare(context))

        val originalPlan = TunAddressStore.default.load()
        val dao = PrivateDatabase.profileDao
        val originalProfile = dao.getSelected()
        val fixture = ClashProfile(
            name = "Local TUN fixture",
            yamlContent = """
                ipv6: true
                mode: direct
                proxies: []
                rules: ["MATCH,DIRECT"]
            """.trimIndent(),
            autoUpdate = false,
        )
        fixture.id = dao.insert(fixture)
        val defaults = TunAddressPlan.DEFAULT
        val custom = checkNotNull(TunAddressPlan.parse("192.168.140.0/24", "fd86:13f::/64"))
        try {
            dao.select(fixture.id)
            // A downgraded APK retains saved preferences but has to start with
            // the legacy address contract instead of half-applying them.
            TunAddressStore.default.save(if (supportsCustom) defaults else custom)
            val originalInterface = startVpn(defaults)
            val originalRun = checkNotNull(AppGraph.runtime.lifecycle.value.runId)
            compose.onNodeWithTag("tab_settings").performClick()
            openEditor()
            assertShown(defaults.ipv4Cidr, substring = true)
            if (!supportsCustom) {
                assertStringShown(R.string.settings_tun_unsupported)
                compose.onNodeWithTag("settings_tun_ipv4", useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithTag("settings_tun_ipv6", useUnmergedTree = true).assertDoesNotExist()
                assertTrue(
                    compose.onAllNodes(
                        hasTestTag("settings_tun_save") and isEnabled(),
                        useUnmergedTree = true,
                    ).fetchSemanticsNodes().isEmpty(),
                )
                assertEquals(custom, TunAddressStore.default.load())
                assertEquals(originalInterface, assertKernelPlan(defaults))
                return
            }

            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("settings_tun_ipv4").fetchSemanticsNodes().isNotEmpty()
            }
            val ipv4 = compose.onNodeWithTag("settings_tun_ipv4").performScrollTo()
            val save = compose.onNodeWithTag("settings_tun_save", useUnmergedTree = true)
            ipv4.performTextReplacement("192.168.140.1/24")
            save.performClick()
            assertStringShown(R.string.settings_tun_ipv4_invalid)
            assertEquals(defaults, TunAddressStore.default.load())
            assertEquals(originalRun, AppGraph.runtime.lifecycle.value.runId)
            assertEquals(originalInterface, assertKernelPlan(defaults))

            ipv4.performTextReplacement(custom.ipv4Subnet)
            compose.onNodeWithTag("settings_tun_ipv6").performScrollTo().performTextReplacement(custom.ipv6Subnet)
            save.performClick()
            compose.waitUntil(5_000) {
                TunAddressStore.default.load() == custom &&
                    compose.onAllNodesWithTag("settings_tun_save").fetchSemanticsNodes().isEmpty()
            }
            assertEquals(originalRun, AppGraph.runtime.lifecycle.value.runId)
            assertEquals(originalInterface, assertKernelPlan(defaults))

            // Reopening the dialog still shows actual addresses for copying.
            openEditor()
            assertShown(defaults.ipv4Cidr, substring = true)
            compose.onNodeWithTag("settings_tun_copy_ipv4").performScrollTo().performClick()
            compose.runOnIdle {
                val clipboard = context.getSystemService(ClipboardManager::class.java)!!
                assertEquals(defaults.ipv4Address, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }

            stopVpn(context)
            startVpn(custom)
            assertNotEquals(originalRun, AppGraph.runtime.lifecycle.value.runId)
            assertShown(custom.ipv4Cidr, substring = true)
            assertShown(custom.ipv6Cidr, substring = true)
        } finally {
            try {
                if (AppGraph.runtime.state.value != ServiceState.Stopped) stopVpn(context)
            } finally {
                TunAddressStore.default.save(originalPlan)
                if (originalProfile != null) dao.select(originalProfile.id) else dao.deselectAll()
                dao.delete(fixture)
            }
        }
    }

    private fun openEditor() {
        compose.onNodeWithTag("settings_tun_subnet").performScrollTo().performClick()
        // The alert owns a separate Compose window that may appear only after
        // the click's next frame; wait for the dialog, not an enabled control.
        compose.waitUntil(10_000) {
            compose.onAllNodes(isDialog(), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertStringShown(res: Int) = assertShown(compose.activity.getString(res))

    private fun assertShown(value: String, substring: Boolean = false) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(value, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun startVpn(expected: TunAddressPlan): String {
        val activity = compose.activity
        compose.runOnIdle { assertTrue(VpnService.start(activity)) }
        compose.waitUntil(30_000) {
            val snapshot = AppGraph.runtime.lifecycle.value
            snapshot.session != null && snapshot.tunAddresses?.ipv4Cidr == expected.ipv4Cidr
        }
        assertEquals(expected.ipv6Cidr, AppGraph.runtime.lifecycle.value.tunAddresses?.ipv6Cidr)
        return assertKernelPlan(expected)
    }

    private fun stopVpn(context: Context) {
        runBlocking { assertNull(AppGraph.runtime.disconnect(context)) }
        compose.waitUntil(20_000) { AppGraph.runtime.state.value == ServiceState.Stopped && AppGraph.runtime.lifecycle.value.session == null }
        assertNull(AppGraph.runtime.lifecycle.value.tunAddresses)
    }

    private fun assertKernelPlan(plan: TunAddressPlan): String {
        // The framework can hide a VPN NetworkAgent from allNetworks for this
        // app UID, especially in this emulator with no validated Internet.
        // Read the kernel addresses independently of Binder and framework
        // visibility. The fixture is opt-in and has already verified the AVD.
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        val addresses = ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand("ip -o addr show"))
            .bufferedReader().use { it.readLines() }
        val byInterface = addresses.mapNotNull { row ->
            val match = LINUX_ADDRESS.find(row) ?: return@mapNotNull null
            match.groupValues[1] to numericCidr(match.groupValues[2])
        }.groupBy({ it.first }, { it.second })
        val expected = setOf(numericCidr(plan.ipv4Cidr), numericCidr(plan.ipv6Cidr))
        val matches = byInterface.filterValues { addresses -> addresses.containsAll(expected) }.keys
        assertEquals("Expected one kernel interface carrying both local VPN addresses; observed: " + addresses, 1, matches.size)
        return matches.single()
    }

    private fun numericCidr(cidr: String): Pair<InetAddress, Int> =
        InetAddress.getByName(cidr.substringBefore('/')) to cidr.substringAfter('/').toInt()

    private companion object {
        val LINUX_ADDRESS = Regex("""^\d+:\s+(\S+)\s+inet6?\s+([0-9A-Fa-f:.]+/\d+)""")
    }
}
