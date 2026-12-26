package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedPeerMoonManagementTest {
    @Test
    fun managementCommandsRequireTheExactTopLevelInstallationAndKeepDiagnosticWireFormat() {
        fun command(number: Any) = JSONObject().put("ownerInstallationSequence", number)
        for (value in listOf<Any>(2L, 3.1, 3.0, "3", true, JSONObject.NULL)) {
            assertFalse(HostedPeerMoonManagement.matchesInstallation(command(value), false, 3L))
        }
        assertFalse(HostedPeerMoonManagement.matchesInstallation(command(0), false, 0L))
        assertFalse(HostedPeerMoonManagement.matchesInstallation(JSONObject(), false, 3L))
        assertTrue(HostedPeerMoonManagement.matchesInstallation(command(3), false, 3L))
        assertTrue(HostedPeerMoonManagement.matchesInstallation(command(Long.MAX_VALUE), false, Long.MAX_VALUE))
        val mixed = command(3).put("args", command(4))
        assertFalse(HostedPeerMoonManagement.matchesInstallation(mixed, false, 4L))
        assertFalse(HostedPeerMoonManagement.matchesInstallation(mixed, true, 3L))
        assertTrue(HostedPeerMoonManagement.matchesInstallation(mixed, true, 4L))
    }

    @Test
    fun firstFailureAndFailedRepollDoNotInventEmptyOrReuseOldPeers() {
        val page = HostedPeerMoonManagement.PeerPage()
        val snapshot = JSONObject()
        fun expect(state: String, observed: Boolean, count: Int) {
            page.decorate(snapshot)
            assertEquals(state, snapshot.getString("hostedPeerState"))
            assertEquals(observed, snapshot.getBoolean("peersObserved"))
            assertEquals(count, snapshot.getJSONArray("peers").length())
        }
        expect("loading", false, 0)
        page.complete(null)
        expect("unavailable", false, 0)
        val reply = JSONObject().put("state", "empty").put("peers", JSONArray())
        page.complete(HostedPeerMoonManagement.peerRows(reply))
        expect("empty", true, 0)
        val peer = JSONObject().put("id", "0011223344").put("role", "Moon").put("paths", JSONArray())
        reply.put("state", "observed").put("peers", JSONArray().put(peer))
        page.complete(HostedPeerMoonManagement.peerRows(reply))
        expect("observed", true, 1)
        val row = snapshot.getJSONArray("peers").getJSONObject(0)
        assertTrue(row.isNull("latency"))
        assertFalse(row.getBoolean("direct"))
        peer.remove("paths")
        page.complete(HostedPeerMoonManagement.peerRows(reply))
        expect("unavailable", false, 0)
    }

    @Test
    fun latePeerReplyCannotFinishTheReopenedPage() {
        val reader = HostedPeerMoonManagement.Installation(7L)
        reader.observePeers(true)
        val started = checkNotNull(reader.page)
        reader.observePeers(true)
        assertTrue(reader.page === started)
        reader.observePeers(false)
        assertNull(reader.page)
        reader.observePeers(true)
        started.complete("[]")
        val connection = JSONObject()
        checkNotNull(reader.page).decorate(connection)
        assertEquals("loading", connection.getString("hostedPeerState"))
        assertFalse(connection.getBoolean("peersObserved"))
    }

    @Test
    fun replacementReaderHasNoPriorTokensEventsOrWaitersEvenAtSameSdkEpoch() = runBlocking {
        val old = HostedPeerMoonManagement.Installation(7L)
        old.recordMoons("old")
        old.recordMoons("old")
        assertEquals(1L, old.moonEvent?.first)
        old.editResults["token"] = JSONObject.NULL
        val pending = old.callbacks.begin(41L)
        val wait = checkNotNull(old.callbacks.attach(pending, 5L))
        old.callbacks.invalidate()
        assertTrue(wait.isCompleted)
        assertNull(wait.await())

        val next = HostedPeerMoonManagement.Installation(8L)
        assertNull(next.moonEvent)
        assertTrue(next.editResults.isEmpty())
        val active = checkNotNull(next.callbacks.attach(next.callbacks.begin(41L), 5L))
        old.callbacks.publish(41L, 5L, "moons", JSONObject())
        old.recordMoons("late")
        assertNull(next.moonEvent)
        assertFalse(active.isCompleted)
        next.callbacks.publish(41L, 5L, "moons", JSONObject())
        assertTrue(active.isCompleted)
        assertNotNull(active.await())
    }
}
