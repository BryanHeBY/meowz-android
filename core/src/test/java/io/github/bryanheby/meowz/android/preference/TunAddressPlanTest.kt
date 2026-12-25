package io.github.bryanheby.meowz.android.preference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TunAddressPlanTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun defaultsPreserveExistingAddresses() {
        val plan = TunAddressPlan.DEFAULT
        assertEquals("172.19.0.1/30", plan.ipv4Cidr)
        assertEquals("172.19.0.2", plan.ipv4Dns)
        assertEquals("fdfe:dcba:9876::1/126", plan.ipv6Cidr)
    }

    @Test
    fun derivesAddressesFromCanonicalNetworkWithoutLookingUpNames() {
        val plan = checkNotNull(TunAddressPlan.parse(" 172.28.91.0/27 ", "FD12:AB::/64"))
        assertEquals("172.28.91.0/27", plan.ipv4Subnet)
        assertEquals("172.28.91.1/27", plan.ipv4Cidr)
        assertEquals("172.28.91.2", plan.ipv4Dns)
        assertEquals("fd12:ab::/64", plan.ipv6Subnet)
        assertEquals("fd12:ab::1/64", plan.ipv6Cidr)
        assertTrue(TunAddressPlan.validIpv4Subnet("10.0.0.0/8"))
        assertTrue(TunAddressPlan.validIpv4Subnet("172.16.0.0/12"))
        assertTrue(TunAddressPlan.validIpv4Subnet("192.168.0.0/16"))
        assertTrue(TunAddressPlan.validIpv6Subnet("fc00::/7"))
    }

    @Test
    fun rejectsMisalignedTooSmallAndNonPrivateRanges() {
        listOf(
            "172.19.0.1/30", "10.0.0.0/31", "10.0.0.0/7", "172.16.0.0/11",
            "192.168.0.0/15", "8.8.8.0/24", "100.64.0.0/10", "127.0.0.0/8",
            "224.0.0.0/8", "010.0.0.0/8", "10.0.0/8", "10.0.0.256/30",
            "localhost/24", "192.168.0.0/+16", "192.168.0.0/24/24",
        ).forEach { assertFalse(it, TunAddressPlan.validIpv4Subnet(it)) }
        listOf(
            "2001:db8::/64", "fe80::/64", "::/0", "fd12::1/64", "fd12::/127",
            "fd12::%wlan0/64", "::ffff:192.0.2.1/96", "not-a-name/64",
        ).forEach { assertFalse(it, TunAddressPlan.validIpv6Subnet(it)) }
    }

    @Test
    fun checksBothOverlapDirectionsAndAllowsAdjacentNetworks() {
        val plan = checkNotNull(TunAddressPlan.parse("172.28.91.0/24", "fd12:ab::/64"))
        assertNull(plan.firstConflict(listOf("0.0.0.0/0", "::/0", "172.28.92.1/24", "fd12:aa::/64")))
        assertEquals("172.28.88.2/21", plan.firstConflict(listOf("172.28.88.2/21")))
        assertEquals("172.28.91.211/28", plan.firstConflict(listOf("172.28.91.211/28")))
        assertEquals("fd12:ab::fe/112", plan.firstConflict(listOf("fd12:ab::fe/112")))
        assertNull(plan.firstConflict(listOf("fd12:ab::fe/112"), ipv6Enabled = false))
    }

    @Test
    fun savedPlanIsVisibleToAnIndependentReaderAndCorruptionIsInactive() {
        val file = tmp.newFile()
        val reader = TunAddressStore(file)
        val writer = TunAddressStore(file)
        assertEquals(TunAddressPlan.DEFAULT, reader.load())
        val plan = checkNotNull(TunAddressPlan.parse("192.168.244.0/26", "fd44:ab::/64"))
        writer.save(plan)
        assertEquals(plan, reader.load())
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
        file.writeText("v2\n192.168.244.0/26\nfd44:ab::/64\n")
        assertEquals(TunAddressPlan.DEFAULT, reader.load())
        file.writeText("x".repeat(129))
        assertEquals(TunAddressPlan.DEFAULT, reader.load())
        writer.save(TunAddressPlan.DEFAULT)
        assertEquals(TunAddressPlan.DEFAULT, reader.load())
    }
}
