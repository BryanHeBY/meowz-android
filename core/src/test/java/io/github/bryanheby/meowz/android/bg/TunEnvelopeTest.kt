package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunEnvelopeTest {
    private val all = TunEnvelope(VpnAppCapture("all"), ipv6 = false, metered = false)

    @Test
    fun `hosted packet MTU comes from the installation and survives queue replacement`() {
        val plan = TunPlan(all, false, """{"hosted_packet_mtu":9999}""", true)
        for (mtu in listOf(1280, 1400, 1500, 4096, 65535)) {
            val initial = Json.parseToJsonElement(plan.nativeConfig(true, hostedMtu = mtu)).jsonObject
            val replacement = Json.parseToJsonElement(plan.copy(dnsHijacking = false).nativeConfig(true, hostedMtu = mtu)).jsonObject
            assertEquals(JsonPrimitive(mtu), initial["hosted_packet_mtu"])
            assertEquals(JsonPrimitive(mtu), replacement["hosted_packet_mtu"])
        }
        assertFalse(Json.parseToJsonElement(plan.nativeConfig(true)).jsonObject.containsKey("hosted_packet_mtu"))
    }

    @Test
    fun `native forwarding JSON preserves DNS snapshot and overlay precedence settings`() {
        val overlay = """{"enabled":true,"clash_app_mode":"exclude","clash_packages":["example.app"]}"""
        val base = Json.parseToJsonElement(overlay).jsonObject
        val before = TunPlan(all, overlayEnabled = true, overlayJson = overlay, dnsHijacking = false)
        val next = before.copy(dnsHijacking = true)
        assertFalse(before.envelope.requiresNewInterface(next.envelope))
        for (meow in listOf(false, true)) {
            for (plan in listOf(before, next)) {
                val wire = Json.parseToJsonElement(plan.nativeConfig(meow)).jsonObject
                assertEquals(JsonPrimitive(meow), wire["proxy_forwarding"])
                assertEquals(JsonPrimitive(plan.dnsHijacking), wire["dns_hijacking"])
                assertEquals(base.toMap(), wire - setOf("proxy_forwarding", "dns_hijacking"))
            }
        }
        val lite = before.copy(overlayEnabled = false, overlayJson = "{}")
        assertEquals(
            mapOf("proxy_forwarding" to JsonPrimitive(true), "dns_hijacking" to JsonPrimitive(false)),
            Json.parseToJsonElement(lite.nativeConfig(true)).jsonObject.toMap(),
        )
    }

    @Test
    fun `wire settings mirror the native address contract and ignore conflicting provider keys`() {
        val addresses = checkNotNull(TunAddressPlan.parse("10.93.12.0/22", "fdcc:42::/64"))
        val overlay = """{"enabled":true,"tun_address_plan":{"version":999}}"""
        val full = TunPlan(all.copy(ipv6 = true, addresses = addresses), true, overlay, true)
        assertTrue(all.requiresNewInterface(full.envelope.copy(ipv6 = false)))
        val supported = Json.parseToJsonElement(full.nativeConfig(true)).jsonObject
        assertEquals(
            Json.parseToJsonElement(
                """{"version":1,"ipv4_address":"10.93.12.1","ipv4_prefix":22,"ipv4_dns":"10.93.12.2","ipv6_address":"fdcc:42::1","ipv6_prefix":64}""",
            ),
            supported["tun_address_plan"],
        )
        val ipv4Only = full.copy(envelope = full.envelope.copy(ipv6 = false))
        val encoded = Json.parseToJsonElement(ipv4Only.nativeConfig(true)).jsonObject
        assertEquals(
            Json.parseToJsonElement(
                """{"version":1,"ipv4_address":"10.93.12.1","ipv4_prefix":22,"ipv4_dns":"10.93.12.2"}""",
            ),
            encoded["tun_address_plan"],
        )
        val defaults = full.copy(envelope = all)
        assertFalse(Json.parseToJsonElement(defaults.nativeConfig(true)).jsonObject.containsKey("tun_address_plan"))
    }

    @Test
    fun `reconnect uses saved addresses only with native support and live changes keep the attachment`() {
        val old = checkNotNull(TunAddressPlan.parse("10.93.12.0/22", "fdcc:42::/64"))
        val saved = checkNotNull(TunAddressPlan.parse("10.94.12.0/22", "fdcc:43::/64"))
        assertEquals(old, selectTunAddresses(old, { error("Must not reload preferences") }, { error("No probe") }))
        assertEquals(TunAddressPlan.DEFAULT, selectTunAddresses(null, { saved }, { false }))
        assertEquals(saved, selectTunAddresses(null, { saved }, { true }))
        assertEquals(TunAddressPlan.DEFAULT, selectTunAddresses(null, { TunAddressPlan.DEFAULT }, { error("No probe") }))
    }

    @Test
    fun `all application capture does not change when overlay adds an app subset`() {
        val combined = all.capture.union(VpnAppCapture("allow", setOf("example.app")))
        assertFalse(all.requiresNewInterface(all.copy(capture = combined)))
        assertFalse(all.requiresNewInterface(all.copy(capture = VpnAppCapture("exclude"))))
    }

    @Test
    fun `adding an allowed package requires a new Android interface`() {
        val limited = all.copy(capture = VpnAppCapture("allow", setOf("example.meow")))
        val combined = limited.capture.union(VpnAppCapture("allow", setOf("example.zt")))
        assertTrue(limited.requiresNewInterface(limited.copy(capture = combined)))
        assertTrue(limited.requiresNewInterface(all))
    }

    @Test
    fun `the IPv6 and metered flags are part of the VPN envelope`() {
        assertTrue(all.requiresNewInterface(all.copy(ipv6 = true)))
        assertTrue(all.requiresNewInterface(all.copy(metered = true)))
    }
}
