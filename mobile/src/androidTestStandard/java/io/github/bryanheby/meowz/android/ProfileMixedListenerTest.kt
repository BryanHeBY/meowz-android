package io.github.bryanheby.meowz.android

import android.content.Context
import kotlinx.coroutines.runBlocking
import android.os.Build
import android.system.OsConstants
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.bg.VpnService
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.database.PrivateDatabase
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.preference.TunAddressStore
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in disposable emulator test. The app needs normal Android VPN consent. */
class ProfileMixedListenerTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun theEffectiveProfileControlsTheRealListenerWithoutAnotherToggle() {
        val expectedCapability = InstrumentationRegistry.getArguments()
            .getString("profileMixedSupported")?.toBooleanStrictOrNull()
        assumeTrue(expectedCapability != null && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val supportsMixed = checkNotNull(expectedCapability)
        val context = compose.activity.applicationContext
        assertNull(android.net.VpnService.prepare(context))
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val dao = PrivateDatabase.profileDao
        val previousProfile = dao.getSelected()
        val previousPlan = TunAddressStore.default.load()
        val fixtures = mutableListOf<ClashProfile>()

        fun useProfile(entries: String) {
            val profile = ClashProfile(
                name = "Mixed listener fixture",
                yamlContent =
                    "mode: direct\nipv6: true\nproxies: []\nrules: ['MATCH,DIRECT']\n" + entries,
                autoUpdate = false,
            )
            profile.id = dao.insert(profile)
            fixtures += profile
            dao.select(profile.id)
            compose.runOnIdle { assertTrue(VpnService.start(compose.activity)) }
            compose.waitUntil(30_000) { AppGraph.runtime.lifecycle.value.session?.profileId == profile.id }
        }

        try {
            TunAddressStore.default.save(TunAddressPlan.DEFAULT)
            useProfile("mixed-port: $port\nallow-lan: false\nbind-address: '*'\nauthentication: ['fixture:example']\n")
            if (supportsMixed) {
                fun negotiate(source: InetAddress): ByteArray = Socket().use { client ->
                    client.bind(InetSocketAddress(source, 0))
                    client.connect(InetSocketAddress(loopback, port), 1_500)
                    client.soTimeout = 2_000
                    val output = client.getOutputStream()
                    val input = DataInputStream(client.getInputStream())
                    output.write(byteArrayOf(5, 1, 0))
                    ByteArray(2).also(input::readFully)
                }
                // Preserve the embedded core's ordinary localhost policy;
                // test the credentials from a different private fixture source.
                assertArrayEquals(byteArrayOf(5, 0), negotiate(loopback))
                assertArrayEquals(byteArrayOf(5, -1), negotiate(InetAddress.getByName("127.0.0.2")))

                // A wildcard in the YAML cannot override allow-lan: false.
                assertRefuses(InetAddress.getByName(TunAddressPlan.DEFAULT.ipv4Address), port)
            } else {
                // The old core must retain the old stripped-profile behavior.
                assertRefuses(loopback, port)
            }
            stopVpn(context)
            assertRefuses(loopback, port)

            val defaultPort = 7895
            val defaultProfile = "allow-lan: true\nbind-address: '*'\n"
            if (MeowzAndroidCore.nativeProfileMixedCapability() >= 2) {
                // Keep the fixture as the actual socket owner. A successful
                // VPN start here cannot come from a preflight bind result.
                ServerSocket(defaultPort, 1, loopback).use {
                    useProfile(defaultProfile)
                    compose.waitUntil(10_000) {
                        AppGraph.runtime.lifecycle.value.mixedListener?.let { status ->
                            status.state == "failed" && status.stage == "bind" &&
                                status.port == defaultPort && status.errno == OsConstants.EADDRINUSE
                        } == true
                    }
                    assertTrue(AppGraph.runtime.state.value == ServiceState.Connected)
                    stopVpn(context)
                }
                useProfile(defaultProfile)
                compose.waitUntil(10_000) {
                    AppGraph.runtime.lifecycle.value.mixedListener?.endpoint == "127.0.0.1:$defaultPort"
                }
                Socket().use { client ->
                    client.connect(InetSocketAddress(loopback, defaultPort), 1_500)
                    client.soTimeout = 2_000
                    client.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(DataInputStream(client.getInputStream())::readFully))
                }
                assertRefuses(InetAddress.getByName(TunAddressPlan.DEFAULT.ipv4Address), defaultPort)
                stopVpn(context)
                useProfile("mixed-port: 0\n")
                assertRefuses(loopback, defaultPort)
            } else {
                useProfile(defaultProfile)
                assertRefuses(loopback, port)
            }
        } finally {
            try {
                if (AppGraph.runtime.state.value != ServiceState.Stopped) stopVpn(context)
            } finally {
                TunAddressStore.default.save(previousPlan)
                if (previousProfile != null) dao.select(previousProfile.id) else dao.deselectAll()
                fixtures.forEach { dao.delete(it) }
            }
        }
    }

    private fun stopVpn(context: Context) {
        runBlocking { assertNull(AppGraph.runtime.disconnect(context)) }
        compose.waitUntil(20_000) { AppGraph.runtime.state.value == ServiceState.Stopped && AppGraph.runtime.lifecycle.value.session == null }
    }

    private fun assertRefuses(address: InetAddress, port: Int) {
        try {
            Socket().use { socket -> socket.connect(InetSocketAddress(address, port), 1_500) }
            fail("An inactive profile listener accepted a connection at the fixture address")
        } catch (_: ConnectException) {
            // This checks the actual socket, not a configuration echo from the UI.
        }
    }
}
