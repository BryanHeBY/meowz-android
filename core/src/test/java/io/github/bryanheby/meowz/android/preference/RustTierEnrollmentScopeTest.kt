package io.github.bryanheby.meowz.android.preference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RustTierEnrollmentScopeTest {
    @Test fun exactReviewIsCanonicalAndIndependentOfInputList() {
        val source = mutableListOf(" 192.168.24.0/24 ", "10.11.12.0/24")
        val (id, scope) = RustTierPrivateConsentStore.reviewableScope(" 12345678ABCDEF02 ", source)
        source.clear()
        assertEquals("12345678abcdef02", id)
        assertEquals(listOf("10.11.12.0/24", "192.168.24.0/24"), scope)
    }

    @Test fun rejectsUnknownNetworkPublicDefaultGatewayAndAmbiguousScopes() {
        assertThrows(IllegalArgumentException::class.java) {
            RustTierPrivateConsentStore.reviewableScope("0000000000000000", listOf("10.11.12.0/24"))
        }
        for (scope in listOf(
            emptyList(), listOf("0.0.0.0/0"), listOf("8.8.8.8/32"), listOf("10.11.12.1/24"),
            listOf("172.19.0.0/30"), listOf("::/0"), listOf("10.11.12.0/24", " 10.11.12.0/24 "),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                RustTierPrivateConsentStore.reviewableScope("12345678abcdef02", scope)
            }
        }
    }
}
