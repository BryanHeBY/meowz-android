package io.github.bryanheby.meowz.android.ksu

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KsuMixedStatusTest {
    @Test fun legacyConfiguredPortDoesNotBecomeASocketReceipt() {
        val status = Json.decodeFromString<KsuStatusResponse>(
            """{"runtime":{"state":"connected","actualPorts":{"mixedPort":7890}}}""",
        )
        assertNull(status.toVpnLifecycle(1, "/fixture.sock").mixedListener)
    }

    @Test fun bindConflictDoesNotTurnConnectedTproxyIntoFailedTunnel() {
        val status = Json.decodeFromString<KsuStatusResponse>(
            """{"runtime":{"state":"connected","mixedListener":{"state":"failed","stage":"bind","address":"::1","port":7890,"errno":98}}}""",
        )
        val lifecycle = status.toVpnLifecycle(1, "/fixture.sock")
        assertEquals("Connected", lifecycle.state.name)
        assertEquals("[::1]:7890", lifecycle.mixedListener?.endpoint)
        assertEquals(98, lifecycle.mixedListener?.errno)
    }
}
