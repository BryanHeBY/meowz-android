package io.github.bryanheby.meowz.android.ui

import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuCapabilitiesSnapshot
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuLanInterface
import io.github.bryanheby.meowz.android.contract.KsuLanMode
import io.github.bryanheby.meowz.android.contract.KsuLanPolicy
import io.github.bryanheby.meowz.android.contract.KsuLanSelection
import io.github.bryanheby.meowz.android.contract.KsuLanSnapshot
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KsuLanEditorTest {
    private val snapshot = KsuDaemonSnapshot(
        lan = KsuLanSnapshot(
            explicit = KsuLanPolicy(false, listOf(KsuLanSelection("lxcbr0"))),
            forward = KsuLanPolicy(false, listOf(KsuLanSelection("ap0", listOf("192.168.3.0/24")))),
            interfaces = emptyList(),
            configuredMixedPort = 7890,
            binding = 2,
        ),
    )

    @Test
    fun `probe support never stands in for a missing installed firewall family`() {
        val running = snapshot.copy(
            actualMode = KsuProxyMode.TPROXY,
            actualFirewallV4 = "iptables",
            capabilities = KsuCapabilitiesSnapshot(
                tproxyV6 = true,
                firewallV4Backend = "nftables",
                firewallV6Backend = "nftables",
            ),
        )
        assertEquals("iptables" to "none", running.installedFirewallLabels("none"))
        val v6 = running.copy(actualFirewallV4 = "", actualFirewallV6 = "iptables")
        assertEquals("none" to "iptables", v6.installedFirewallLabels("none"))
    }

    @Test
    fun `pending ingress cleanup takes precedence over the disabled switch only for forwarding`() {
        val stopped = snapshot.copy(pendingCleanup = listOf("forwarding", "tproxy"))
        assertFalse(requireNotNull(stopped.lan).forward.enabled)
        assertTrue(stopped.awaitingWithdrawal(KsuLanMode.FORWARD))
        assertFalse(stopped.awaitingWithdrawal(KsuLanMode.EXPLICIT))
        assertFalse(snapshot.awaitingWithdrawal(KsuLanMode.FORWARD))
    }

    @Test
    fun `missing networks retain their selection and each editor owns only one card`() {
        for (mode in KsuLanMode.entries) {
            val editor = KsuLanEditor(snapshot, mode, enable = true)
            assertEquals(snapshot.lan?.policy(mode)?.copy(enabled = true), editor.candidate())
            assertNull(editor.copy(selected = emptyMap()).candidate())
            assertEquals(KsuLanPolicy(false, emptyList()), editor.copy(enable = false, selected = emptyMap()).candidate())
        }
    }

    @Test
    fun `unchecking then rechecking an interface retains edited source limits`() {
        val editor = KsuLanEditor(snapshot, KsuLanMode.FORWARD, enable = true)
        val changed = editor.edit("ap0", "192.168.3.42/32")
        val deselected = changed.edit("ap0", null)
        assertNull(deselected.candidate())
        assertEquals(changed.candidate(), deselected.edit("ap0", "").candidate())
        assertEquals(emptyList<String>(), changed.edit("ap0", "").candidate()?.interfaces?.single()?.sources)
    }

    @Test
    fun `TUN and system proxy keep transparent forwarding disabled`() {
        for (mode in listOf(KsuProxyMode.TUN, KsuProxyMode.SYSTEM_PROXY)) {
            val base = snapshot.copy(desiredMode = mode)
            assertNull(KsuLanEditor(base, KsuLanMode.FORWARD, true).candidate())
            assertTrue(KsuLanEditor(base, KsuLanMode.EXPLICIT, true).candidate()?.enabled == true)
        }
    }

    @Test
    fun `empty CIDR means directly connected only and malformed mixed lists never become empty`() {
        assertEquals(emptyList<String>(), ksuParseSources("  "))
        assertEquals(listOf("10.10.4.2/32", "fd00::/64"), ksuParseSources("10.10.4.2/32， fd00::/64"))
        assertEquals(listOf("10.10.4.0/24"), ksuParseSources("10.10.4.2/24"))
        assertEquals(listOf("fd00:0:0:0:8000:0:0:0/65"), ksuParseSources("fd00::8888:0:0:1/65"))
        for (invalid in listOf("0.0.0.0/0", "127.0.0.1/32", "::1/128", "ff00::/8", "::/0", "host/24", "::/129", "")) {
            assertNull(ksuParseSources("10.10.4.0/24,$invalid"))
        }
        for (name in listOf("lo", "lxc*", "+", "wlan 0", "invalid/0", "", "-iface", "x".repeat(16))) {
            assertFalse(ksuValidInterfaceName(name))
        }
        assertTrue(ksuValidInterfaceName("eth1.22"))
    }

    @Test
    fun `forwarding failure cannot replace an explicit interface receipt`() {
        val link = KsuLanInterface(
            name = "veth1", kind = "lxc", listening = listOf("10.1.0.3"),
            forwardError = "firewall_failed",
        )
        assertEquals(R.string.ksu_lan_if_lxc, link.kindLabel())
        assertNull(ksuLanErrorRes(link.errorFor(KsuLanMode.EXPLICIT)))
        assertEquals(R.string.ksu_lan_no_firewall, ksuLanErrorRes(link.errorFor(KsuLanMode.FORWARD)))
        assertEquals(R.string.ksu_lan_missing_receipt, ksuLanErrorRes("private-detail"))
    }
}
