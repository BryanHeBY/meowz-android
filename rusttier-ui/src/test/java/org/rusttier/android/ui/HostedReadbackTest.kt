package org.rusttier.android.ui

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostedReadbackTest {
    private val edit = MoonEdit("current", "0000000000000001", null, "", null, remove = true)
    private val applied = JSONObject().put(edit.token, JSONObject.NULL)

    @Test fun removalRequiresOwnTokenAndActualAbsence() {
        assertFalse(edit.confirmed(JSONObject().put("previous", JSONObject.NULL), false))
        assertFalse(edit.confirmed(applied, true))
        assertEquals("unconfirmed", edit.readbackFailure(applied, true, null))
        assertTrue(edit.confirmed(applied, false))
        assertFalse(edit.copy(remove = false).confirmed(applied, false))
        assertTrue(edit.copy(remove = false).confirmed(applied, true))
    }

    @Test fun passiveListsCannotDismissActionFailures() {
        assertEquals("busy", edit.readbackFailure(JSONObject(), true, "busy"))
        val failed = JSONObject().put(edit.token, "timeout")
        assertEquals("timeout", edit.readbackFailure(failed, false, null))
        assertFalse(edit.confirmed(failed, false))
    }

    @Test fun emptyRequiresObservationAndMoonHasItsOwnCapability() {
        assertEquals(R.string.rusttier_peer_unavailable, ConnectionState().emptyPeerMessage())
        assertEquals(R.string.rusttier_peer_loading, ConnectionState(hostedPeerState = "loading").emptyPeerMessage())
        assertEquals(R.string.rusttier_no_peers,
            ConnectionState(peersObserved = true, hostedPeerState = "empty").emptyPeerMessage())
        assertEquals(R.string.rusttier_peer_unavailable,
            ConnectionState(peersObserved = true, hostedPeerState = "unavailable").emptyPeerMessage())
        val host = RustTierHostCapabilities(supportsPeerSpeedTest = false, supportsMoonSpeedTest = true,
            supportsMoonFileImport = false)
        assertFalse(host.supportsPeerSpeedTest)
        assertFalse(host.supportsMoonFileImport)
        assertTrue(host.supportsMoonSpeedTest)
    }
}
