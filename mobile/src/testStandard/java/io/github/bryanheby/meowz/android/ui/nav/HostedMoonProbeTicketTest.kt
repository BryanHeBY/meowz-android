package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.rusttier.android.ui.MoonEntry
import org.rusttier.android.ui.MoonRoot

class HostedMoonProbeTicketTest {
    private val moon = MoonEntry("0000103030303030", waiting = false, revision = 7,
        roots = listOf(MoonRoot("1133445566", listOf("tcp://moon.test:19994", "udp://moon.test:19994"))))
    private val token = "c7595e74-9da1-42f0-8d40-1461cdb578b1"
    private val sweep = """{"world":"0000103030303030","requestId":"$token","revision":7}"""
    private val single = """{"world":"0000103030303030","requestId":"$token","revision":7,
        "root":"1133445566","endpoint":"udp://moon.test:19994"}"""

    @Test fun singleProbeBindsTheSelectedEndpointRevisionAndWorld() {
        val selected = moon.endpoints().last()
        val ticket = requireNotNull(HostedMoonProbeTicket.parse(moon, selected, single))
        assertEquals(listOf(selected), ticket.targets)
        assertNull(HostedMoonProbeTicket.parse(moon, null, single))
        assertNull(HostedMoonProbeTicket.parse(moon, selected, sweep))
        assertNull(HostedMoonProbeTicket.parse(moon, moon.endpoints().first(), single))
        assertNull(HostedMoonProbeTicket.parse(moon.copy(revision = 8), selected, single))
        assertNull(HostedMoonProbeTicket.parse(moon.copy(roots = emptyList()), selected, single))
        for (invalid in listOf(single.replace(moon.id, "0000103030303031"), single.replace("1133445566", "1133445567"),
            single.replace(token, "bad"), single.replace("requestId", "id"), single.replace(":7,", ":\"7\","))) {
            assertNull(HostedMoonProbeTicket.parse(moon, selected, invalid))
        }
    }

    @Test fun sweepReturnsOriginalSdkTokenWithIndependentPerEndpointTransports() {
        val ticket = requireNotNull(HostedMoonProbeTicket.parse(moon, null, sweep))
        val authority = HostedMoonDiagnosticsAuthority(HostedMoonProbeScope(1, 2, 3, 4), "1122334455000005")
        val requests = ticket.targets.map { ticket.transport(it, authority) }
        assertEquals(2, requests.map { it.id }.distinct().size)
        assertTrue(requests.none { it.id == token })
        val result = Json.parseToJsonElement(ticket.response(listOf(
            HostedMoonResult.Latency(12), HostedMoonResult.Failed(HostedMoonFailure.Timeout),
        ))).jsonObject
        assertEquals(JsonPrimitive(token), result["requestId"])
        assertEquals(JsonPrimitive(moon.id), result["id"])
        assertEquals(JsonPrimitive(7), result["revision"])
        assertEquals(JsonPrimitive(false), result["unavailable"])
        val rows = result.getValue("results").jsonArray
        assertEquals(JsonPrimitive("verified"), rows[0].jsonObject["outcome"])
        assertEquals(JsonPrimitive(12), rows[0].jsonObject["elapsedMs"])
        assertEquals(JsonPrimitive("timed-out"), rows[1].jsonObject["outcome"])
        assertEquals(JsonNull, rows[1].jsonObject["elapsedMs"])
        val missing = Json.parseToJsonElement(ticket.response(listOf(null, null))).jsonObject
        assertEquals(JsonPrimitive(token), missing["requestId"])
        assertEquals(JsonPrimitive(true), missing["unavailable"])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun deadlineWaitsForBinderDrainButNeverIndefinitely() = runTest {
        val probe = requireNotNull(HostedMoonProbeTicket.parse(moon, null, sweep))
        val worker = launch { delay(90) }
        val normal = probe.timeoutResponse(worker)
        assertEquals(90L, currentTime)
        val stuck = Job()
        assertEquals(normal, probe.timeoutResponse(stuck))
        assertTrue(stuck.isActive)
        stuck.cancel()
        assertEquals(90L + HostedMoonProbeTicket.DRAIN_MS, currentTime)
        assertTrue(HostedMoonProbeTicket.TIMEOUT_MS + HostedMoonProbeTicket.DRAIN_MS < 30_000L)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun oneDeadlineForAllEndpointsReleasesBeforeSdkAndLateCallCannotClearRetry() = runTest {
        val first = requireNotNull(HostedMoonProbeTicket.parse(moon, null, sweep))
        val retry = requireNotNull(HostedMoonProbeTicket.parse(moon, null, sweep.replace(token, token.dropLast(1) + "2")))
        val calls = HostedMoonCallSlot<HostedMoonProbeTicket>()
        var timeout: String? = null
        calls.startProbe(first, this) {
            assertTrue(calls.clear(it))
            timeout = it.response(failure = "timeout")
            calls.startProbe(retry, this) { fail("completed retry expired") }
        }
        assertTrue(HostedMoonProbeTicket.TIMEOUT_MS in 1L until 30_000L)
        advanceTimeBy(HostedMoonProbeTicket.TIMEOUT_MS)
        assertSame(first, calls.active)
        runCurrent()
        val result = Json.parseToJsonElement(requireNotNull(timeout)).jsonObject
        assertEquals(JsonPrimitive(token), result["requestId"])
        assertEquals(JsonPrimitive("timeout"), result["errorStage"])
        assertEquals(JsonPrimitive(true), result["unavailable"])
        assertFalse(calls.clear(first))
        assertSame(retry, calls.active)
        assertTrue(calls.clear(retry))
        advanceTimeBy(30_000)
        assertNull(calls.active)
    }
}
