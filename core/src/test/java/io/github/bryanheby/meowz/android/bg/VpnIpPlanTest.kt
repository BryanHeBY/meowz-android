package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import org.junit.Assert.assertEquals
import org.junit.Test

class VpnIpPlanTest {
    @Test
    fun `without IPv6 the VPN still routes IPv4 and DNS, and supplies no IPv6 exception`() {
        assertEquals(
            listOf("address 172.19.0.1/30", "dns 172.19.0.2", "route 0.0.0.0/0"),
            builderCalls(ipv6 = false),
        )
    }

    @Test
    fun `IPv6 adds both the TUN address and default VPN route while DNS stays in the TUN`() {
        assertEquals(
            listOf("address 172.19.0.1/30", "dns 172.19.0.2", "route 0.0.0.0/0",
                "address fdfe:dcba:9876::1/126", "route ::/0"),
            builderCalls(ipv6 = true),
        )
    }

    @Test
    fun `custom local addresses are installed in the Android interface and DNS stays in the subnet`() {
        val plan = checkNotNull(TunAddressPlan.parse("192.168.140.0/24", "fd00:1234::/64"))
        assertEquals(
            listOf("address 192.168.140.1/24", "dns 192.168.140.2", "route 0.0.0.0/0",
                "address fd00:1234::1/64", "route ::/0"),
            builderCalls(true, plan),
        )
        assertEquals(
            listOf("address 192.168.140.1/24", "dns 192.168.140.2", "route 0.0.0.0/0"),
            builderCalls(false, plan),
        )
    }

    private fun builderCalls(ipv6: Boolean, plan: TunAddressPlan = TunAddressPlan.DEFAULT) = buildList {
        configureVpnIp(
            ipv6,
            { address, prefix -> add("address $address/$prefix") },
            { route, prefix -> add("route $route/$prefix") },
            { dns -> add("dns $dns") },
            plan,
        )
    }
}
