package io.github.bryanheby.meowz.android.ui.nav

import org.junit.Assert.*
import org.junit.Test

class HostedManagementSessionTest {
    private val owner = RustTierTrialUiOwnerKey(1, 2, 3)

    @Test fun peerReceiptCompletesImmediatelyWhileMoonReadsCanStillBeBusy() {
        val session = HostedManagementSession(owner, 9, "a")
        val success = RustTierTrialUiCommandWire.decode("""{"ok":true,"value":{"requestId":"one"}}""")
        assertTrue(session.beginRefresh("one"))
        assertEquals(HostedPeerRefreshResult.Success, session.completePeerRefresh("one", success))
        assertTrue(session.beginRefresh("two"))
        assertNull(session.completePeerRefresh("one", RustTierTrialCommandResult.Failure("busy")))
        assertTrue(session.awaiting("two"))
        assertEquals(HostedPeerRefreshResult.Failure, session.completePeerRefresh("two", success))
        assertTrue(session.beginRefresh("three"))
    }

    @Test fun refreshIsBoundToTheInstanceInstallationAndAction() {
        val old = HostedManagementSession(owner, 9, "a")
        assertTrue(old.matches(owner, 9, "a"))
        assertFalse(old.matches(owner, 10, "a"))
        assertFalse(old.matches(owner, 9, "a", 42, null))
        assertFalse(old.matches(owner, 9, "a", 0, "another-run"))
        assertFalse(old.matches(owner, 9, "b"))
        assertFalse(old.matches(owner.copy(physicalEpoch = 4), 9, "a"))
        val current = HostedManagementSession(owner, 9, "a")
        assertTrue(old.beginRefresh("one"))
        assertTrue(current.beginRefresh("two"))
        assertTrue(old.finishRefresh("one"))
        assertFalse(current.finishRefresh("one"))
        assertFalse(current.beginRefresh("three"))
        assertTrue(current.awaiting("two"))
        assertTrue(current.finishRefresh("two"))
        assertTrue(current.beginRefresh("three"))
        current.abandonRefresh()
        assertFalse(current.finishRefresh("three"))
        assertTrue(current.beginRefresh("four"))
    }
}
