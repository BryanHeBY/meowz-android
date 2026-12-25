package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.HostedPrefix
import org.rusttier.android.HostedRoutePlan

class HostedTunInstallationExpectationTest {
    private val transport = prefix("10.243.0.1/16")
    private val signed = requireNotNull(HostedRoutePlan.parse(
        1500,
        listOf("172.28.5.1/24"),
        listOf("172.28.5.0/24", "172.28.6.0/24", "172.28.7.0/24"),
        dnsRequested = false,
    ))
    private val addresses = signed.addresses + transport
    private val combinedRoutes = signed.routes + prefix("0.0.0.0/0")

    @Test
    fun `enabling proxy cannot commit an outgoing RT only link with the same signed routes`() {
        val expected = HostedTunInstallationExpectation(signed, transport, withProxy = true, replacedInterface = "tun0")
        assertFalse(expected.matches("tun0", 1500, addresses, signed.routes))
        assertFalse(expected.matches("tun1", 1500, addresses, signed.routes))
        assertTrue(expected.matches("tun1", 1500, addresses, combinedRoutes))
    }

    @Test
    fun `disabling proxy cannot commit the previous combined link`() {
        val expected = HostedTunInstallationExpectation(signed, transport, withProxy = false, replacedInterface = "tun1")
        assertFalse(expected.matches("tun1", 1500, addresses, combinedRoutes))
        assertFalse(expected.matches("tun0", 1500, addresses, combinedRoutes))
        assertTrue(expected.matches("tun0", 1500, addresses, signed.routes))
    }

    @Test
    fun `even a matching mode cannot acknowledge an outgoing interface`() {
        val expected = HostedTunInstallationExpectation(signed, transport, withProxy = true, replacedInterface = "tun0")
        assertFalse(expected.matches("tun0", 1500, addresses, combinedRoutes))
    }

    @Test
    fun `the retained descriptor can be recovered and must still install signed reachability`() {
        val expected = HostedTunInstallationExpectation(signed, transport, withProxy = true, replacedInterface = null)
        assertTrue(expected.matches("tun0", 1500, addresses, combinedRoutes))
        assertFalse(expected.matches("tun0", 1500, addresses, combinedRoutes - prefix("172.28.7.0/24")))
        assertFalse(expected.matches("tun0", 1500, signed.addresses, combinedRoutes))
    }

    private fun prefix(text: String): HostedPrefix = requireNotNull(HostedPrefix.parse(text))
}
