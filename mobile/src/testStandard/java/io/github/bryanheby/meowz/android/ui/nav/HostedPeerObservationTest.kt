package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.rusttier.android.ui.PeerObservation
import org.rusttier.android.ui.PeerObservationStatus
import org.rusttier.android.ui.PeerIp

class HostedPeerObservationTest {
    @Test fun serviceNameAndCurrentNetworkAddressReachSdkWithoutAdvertisingExtraOperations() {
        val raw = """{"hasInterface":true,"profiles":[{"id":"1122334455000005","state":"OK","hasInterface":true}],
            "peersObserved":true,"hostedPeerState":"observed","peers":[{"id":"1133445566","name":"Desk",
                "networkIps":[{"networkId":"1122334455000005","address":"10.244.4.11"},
                    {"networkId":"1122334455000006","address":"10.244.4.12"}]}]}"""
        fun decode(value: String, aliases: Map<String, String> = emptyMap()) =
            HostedConnectionDecoder.decode(Json.parseToJsonElement(value).jsonObject, aliases)
        val connection = decode(raw)
        val peer = connection.peers.single()
        assertEquals("Desk", peer.name)
        assertEquals(listOf(PeerIp("1122334455000005", "10.244.4.11")), peer.networkIps)
        assertTrue(peer.speedTestNetworks.isEmpty())
        assertFalse(requireNotNull(connection.peerObservation).supportsIpRequest)
        assertEquals("My alias", decode(raw, mapOf(peer.id to "My alias")).peers.single().name)
        assertTrue(decode(raw.replace("OK", "ACCESS_DENIED")).peers.single().networkIps.isEmpty())
    }

    @Test fun failedReadIsNotEmptyOrFresh() {
        assertNull(hostedPeerObservation(null, null, false, true))
        assertEquals(PeerObservationStatus.Loading, hostedPeerObservation("loading", null, false, true)?.status)
        for (state in listOf("unavailable", "empty", "observed", "unknown")) {
            val result = requireNotNull(hostedPeerObservation(state, 100L, false, true))
            assertEquals(PeerObservationStatus.Failed, result.status)
            assertNull(result.updatedAtMillis)
        }
        assertEquals(PeerObservationStatus.Empty, hostedPeerObservation("empty", 100L, true, true)?.status)
    }

    @Test fun cachedResultsAgeFromTheServiceReadAndDoNotAdvertiseUnwiredActions() {
        val result = requireNotNull(hostedPeerObservation("observed", 100L, true, false))
        assertEquals(PeerObservationStatus.Observed, result.status)
        assertEquals(PeerObservationStatus.Stale, result.at(100L + PeerObservation.STALE_AFTER_MS).status)
        assertFalse(result.supportsIpRequest)
        assertFalse(result.supportsSpeedTest)
        assertEquals(PeerObservationStatus.Failed, hostedPeerObservation("observed", 100L, true, true)?.status)
    }
}
