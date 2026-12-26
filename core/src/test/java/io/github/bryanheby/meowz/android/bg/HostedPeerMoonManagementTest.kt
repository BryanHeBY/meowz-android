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
            assertEquals(observed, snapshot.has("hostedPeersReadAt"))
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
        val readAt = snapshot.getLong("hostedPeersReadAt")
        page.decorate(snapshot)
        assertEquals(readAt, snapshot.getLong("hostedPeersReadAt"))
        val row = snapshot.getJSONArray("peers").getJSONObject(0)
        assertTrue(row.isNull("latency"))
        assertFalse(row.getBoolean("direct"))
        peer.remove("paths")
        page.complete(HostedPeerMoonManagement.peerRows(reply))
        expect("unavailable", false, 0)
    }

    @Test
    fun peerNamesAndCertifiedAddressesAreScopedAgainOnEverySnapshot() {
        val network = "0102030405060708"
        val peer = JSONObject(
            """{"id":"0011223344","name":"home","role":"Leaf","paths":[],"networkIps":[
                {"networkId":"$network","address":"10.244.4.2","extra":"private"},
                {"networkId":"$network","address":"fd00::2"},
                {"networkId":"1122334455667788","address":"10.244.4.3"},
                {"networkId":"$network","address":"host.invalid"},
                {"networkId":"$network","address":"10.244.4.2/16"},
                {"address":"10.244.4.9"}]}""",
        )
        val reply = JSONObject().put("state", "observed").put("peers", JSONArray().put(peer))
        val page = HostedPeerMoonManagement.PeerPage()
        page.complete(HostedPeerMoonManagement.peerRows(reply))
        val profile = JSONObject().put("id", network).put("hasInterface", true).put("state", "OK")
        val connection = JSONObject().put("hasInterface", true).put("profiles", JSONArray().put(profile))
        fun row(): JSONObject {
            page.decorate(connection)
            return connection.getJSONArray("peers").getJSONObject(0)
        }
        val observed = row()
        assertEquals("home", observed.getString("name"))
        val ips = observed.getJSONArray("networkIps")
        assertEquals(2, ips.length())
        assertEquals(network, ips.getJSONObject(0).getString("networkId"))
        assertEquals("10.244.4.2", ips.getJSONObject(0).getString("address"))
        assertFalse(ips.getJSONObject(0).has("extra"))
        assertEquals("fd00::2", ips.getJSONObject(1).getString("address"))

        profile.put("state", "ACCESS_DENIED")
        assertFalse(row().has("networkIps"))
        profile.put("state", "OK").put("hasInterface", false)
        assertFalse(row().has("networkIps"))
        profile.put("hasInterface", true)
        connection.put("hasInterface", false)
        assertFalse(row().has("networkIps"))
        connection.put("hasInterface", true).getJSONArray("profiles").put(profile)
        assertFalse(row().has("networkIps"))
        connection.remove("profiles")
        assertFalse(row().has("networkIps"))

        peer.put("name", "bad\nname")
        page.complete(HostedPeerMoonManagement.peerRows(reply))
        assertFalse(row().has("name"))
    }

    @Test
    fun peerStateMustAgreeWithTheActualRows() {
        val peers = JSONArray()
        val reply = JSONObject().put("state", "observed").put("peers", peers)
        assertNull(HostedPeerMoonManagement.peerRows(reply))
        reply.put("state", "empty")
        peers.put(JSONObject().put("id", "0011223344").put("role", "Leaf").put("paths", JSONArray()))
        assertNull(HostedPeerMoonManagement.peerRows(reply))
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
        old.submittedEdits.add("token")
        val pending = old.callbacks.begin(41L)
        val wait = checkNotNull(old.callbacks.attach(pending, 5L))
        old.callbacks.invalidate()
        assertTrue(wait.isCompleted)
        assertNull(wait.await())

        val next = HostedPeerMoonManagement.Installation(8L)
        assertNull(next.moonEvent)
        assertTrue(next.submittedEdits.isEmpty())
        val active = checkNotNull(next.callbacks.attach(next.callbacks.begin(41L), 5L))
        old.callbacks.publish(41L, 5L, "moons", JSONObject())
        old.recordMoons("late")
        assertNull(next.moonEvent)
        assertFalse(active.isCompleted)
        next.callbacks.publish(41L, 5L, "moons", JSONObject())
        assertTrue(active.isCompleted)
        assertNotNull(active.await())
    }

    @Test
    fun wrongWorldDoesNotConsumeTicketBeforeOrAfterSubmissionReturns() = runBlocking {
        for (early in listOf(true, false)) {
            val replies = HostedManagementReplies<String>()
            val sending = replies.begin(12L)
            fun publish() {
                replies.publish(12L, 3L, "apply", "old-world")
                replies.publish(12L, 3L, "apply", "current-world")
            }
            if (early) publish()
            val waiter = checkNotNull(replies.attach(sending, 3L) { it == "current-world" })
            if (!early) publish()
            assertTrue(waiter.isCompleted)
            assertEquals("current-world", waiter.await())
            replies.finish(sending, 3L, waiter)
        }
    }

    @Test
    fun signedFileIsCheckedAgainstTheRequestedWorldAndForwardedByteForByte() {
        val world = "000000123456789a"
        val row = JSONObject().put("token", "12345678-1234-1234-1234-123456789012")
            .put("id", world).put("remove", false).put("definition", "00ff7f")
        val input = JSONArray().put(row)
        val decoded = HostedPeerMoonManagement.parseEdits(input) {
            assertTrue(it.contentEquals(byteArrayOf(0, -1, 127)))
            world
        }
        assertEquals("00ff7f", decoded?.single()?.definition)
        assertNull(HostedPeerMoonManagement.parseEdits(input) { "000000123456789b" })
        for (bad in listOf("", "0", "zz", "00".repeat(16_384))) {
            row.put("definition", bad)
            assertNull(HostedPeerMoonManagement.parseEdits(input) { error("malformed file") })
        }
        row.remove("definition")
        row.put("seed", "123456789a")
        assertEquals("123456789a", HostedPeerMoonManagement.parseEdits(input) { error("manual") }?.single()?.seed)
    }

    @Test
    fun ordinaryReadsNeverRepeatAnOldEditReceipt() {
        val value = HostedPeerMoonManagement.moonListPayload("""[{"id":"000000123456789a"}]""")
        assertEquals(0, value.getJSONObject("results").length())
        assertEquals(1, value.getJSONArray("entries").length())
    }
}
