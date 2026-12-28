package io.github.bryanheby.meowz.android.preference

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptivePortalStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun aMissingOrMalformedPreferenceCannotEnableBypass() {
        val file = folder.root.resolve("portal")
        val store = CaptivePortalStore(file)
        assertFalse(store.load().enabled)
        for (content in listOf("", "true\nauth.example.com", "damaged\nauth.example.com")) {
            file.writeText(content)
            assertEquals("", store.load().runtimeRules())
        }
    }

    @Test
    fun independentProcessReadsTheSavedSwitchAndCanRestoreTheOffState() = runBlocking {
        val file = folder.root.resolve("portal")
        val writer = CaptivePortalPreference(CaptivePortalStore(file))
        assertEquals(AddCaptivePortalRuleResult.Added("+.hotel.example"),
            writer.addCustomRule("DOMAIN-SUFFIX,hotel.example,DIRECT"))
        val reader = CaptivePortalStore(file)
        assertFalse(reader.load().enabled)
        assertEquals("", reader.load().runtimeRules())

        writer.setEnabled(true)
        assertTrue(reader.load().enabled)
        assertEquals(BUILTIN_CAPTIVE_PORTAL_DOMAINS + "+.hotel.example", reader.load().runtimeRules().lines())
        writer.setEnabled(false)
        assertEquals("", reader.load().runtimeRules())
        assertEquals(listOf("+.hotel.example"), reader.load().customDomains)
    }

    @Test
    fun onlyHostAndSuffixSyntaxCanBecomeRoutingRules() {
        assertEquals("login.hotel.example", normalizeCaptivePortalRule("https://login.hotel.example:443/login"))
        assertEquals("+.hotel.example", normalizeCaptivePortalRule("*.Hotel.Example"))
        assertNull(normalizeCaptivePortalRule("IP-CIDR,10.0.0.0/8,DIRECT"))
        assertNull(normalizeCaptivePortalRule("https://[::1]/"))
    }
}
