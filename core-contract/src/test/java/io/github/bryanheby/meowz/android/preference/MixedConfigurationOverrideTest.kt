package io.github.bryanheby.meowz.android.preference

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MixedConfigurationOverrideTest {
    @Test fun inheritanceKeepsClearAndDisableDistinct() {
        val global = ConfigurationOverride(mixedPort = 7890)
        val profile = ConfigurationOverride(mixedPort = 0)
        assertEquals(0, profile.withInherited(global).mixedPort)
        val cleared = OverrideSection.MIXED.patch(profile, ConfigurationOverride())
        assertEquals(7890, cleared.withInherited(global).mixedPort)
        assertNull(cleared.withInherited(ConfigurationOverride()).mixedPort)
    }

    @Test fun wirePreservesExplicitPortsAndReadsLegacyValues() {
        for (port in listOf(null, 0, 7890, 7895, 65535)) {
            val saved = ConfigurationOverride(mixedPort = port, dnsHijacking = false)
            assertEquals(saved, ConfigurationOverrideCodec.decode(ConfigurationOverrideCodec.encode(saved)))
        }
        assertNull(ConfigurationOverrideCodec.decode("INHERIT").mixedPort)
        val legacy = ConfigurationOverrideCodec.decode("""{"version":1,"dnsHijacking":false}""")
        assertNull(legacy.mixedPort)
        assertEquals(false, legacy.dnsHijacking)
        for (bad in listOf("-1", "65536", "\"7895\"")) {
            assertThrows(IOException::class.java) {
                ConfigurationOverrideCodec.decode("""{"version":1,"mixedPort":$bad}""")
            }
        }
    }
}
