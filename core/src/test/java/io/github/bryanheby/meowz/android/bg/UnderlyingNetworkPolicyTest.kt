package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnderlyingNetworkPolicyTest {
    @Test
    fun declaresUnderlyingNetworkOnlyBelowApi29() {
        for (sdk in listOf(24, 26, 28)) {
            assertTrue("API $sdk must declare underlying network", shouldDeclareUnderlyingNetwork(sdk))
        }
        for (sdk in listOf(29, 31, 33, 36)) {
            assertFalse("API $sdk must let Android track default network", shouldDeclareUnderlyingNetwork(sdk))
        }
    }

    @Test
    fun returnsNullOnApi29PlusEvenWhenPhysicalNetworkIsPresent() {
        for (sdk in listOf(24, 26, 28)) {
            assertEquals(listOf("wifi"), underlyingNetworkDeclaration(sdk, "wifi"))
            assertNull(underlyingNetworkDeclaration<String>(sdk, null))
        }
        for (sdk in listOf(29, 31, 33, 36)) {
            assertNull(underlyingNetworkDeclaration(sdk, "wifi"))
            assertNull(underlyingNetworkDeclaration<String>(sdk, null))
        }
    }
}
