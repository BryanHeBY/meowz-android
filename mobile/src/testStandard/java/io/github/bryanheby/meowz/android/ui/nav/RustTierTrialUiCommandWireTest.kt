package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RustTierTrialUiCommandWireTest {
    @Test fun lowerCamelOperationAndRawArgumentsWithoutCliTextOrOwnerGrant() {
        val args = Json.parseToJsonElement("""{"peer":"0011223344","network":"0011223344556677"}""")
        assertEquals(
            Json.parseToJsonElement(
                """{"ownerInstallationSequence":8,"op":"viewMoons","args":{"peer":"0011223344","network":"0011223344556677"}}""",
            ),
            Json.parseToJsonElement(checkNotNull(RustTierTrialUiCommandWire.encode(HostedUiOperation.ViewMoons, args, 8))),
        )
        assertNull(RustTierTrialUiCommandWire.encode(HostedUiOperation.UpdateMoons, JsonPrimitive("1".repeat(262_145)), 8))
        assertNull(RustTierTrialUiCommandWire.encode(HostedUiOperation.UpdateMoons, args, null))
        assertNull(RustTierTrialUiCommandWire.encode(HostedUiOperation.RefreshPeers, args, 0))
    }

    @Test fun onlyTypedExplicitAckIsSuccess() {
        assertEquals(RustTierTrialCommandResult.Success(JsonNull), RustTierTrialUiCommandWire.decode("""{"ok":true,"value":null}"""))
        assertEquals(RustTierTrialCommandResult.Success(JsonPrimitive(false)), RustTierTrialUiCommandWire.decode("""{"ok":true,"value":false}"""))
        assertEquals(RustTierTrialCommandResult.Failure("stale_owner"), RustTierTrialUiCommandWire.decode("""{"ok":false,"error":"stale_owner"}"""))
        assertEquals(RustTierTrialCommandResult.Failure("missing_owner"), RustTierTrialUiCommandWire.decode(null))
        for (wire in listOf(
            "true", """{"ok":"true","value":1}""", """{"ok":true}""",
            """{"ok":true,"value":null,"error":"busy"}""", """{"ok":false,"error":"raw private payload"}""",
        )) {
            assertEquals(RustTierTrialCommandResult.Failure("backend_error"), RustTierTrialUiCommandWire.decode(wire))
        }
    }

    @Test fun peerRefreshNeedsTheSameRequestIdEvenWhenDataIsUnchanged() {
        fun result(id: String, wire: String?) =
            RustTierTrialUiCommandWire.peerRefreshResult(id, RustTierTrialUiCommandWire.decode(wire))
        val first = """{"ok":true,"value":{"requestId":"first"}}"""
        val second = """{"ok":true,"value":{"requestId":"second"}}"""
        assertEquals(HostedPeerRefreshResult.Success, result("first", first))
        assertEquals(HostedPeerRefreshResult.Success, result("second", second))
        assertEquals(HostedPeerRefreshResult.Failure, result("second", first))
        assertEquals(HostedPeerRefreshResult.Failure, result("second", """{"ok":true,"value":null}"""))
        assertEquals(HostedPeerRefreshResult.Failure, result("1", """{"ok":true,"value":{"requestId":1}}"""))
    }

    @Test fun refreshFailureTimeoutAndCancellationAreTerminalAndDistinct() {
        fun result(wire: String?) =
            RustTierTrialUiCommandWire.peerRefreshResult("current", RustTierTrialUiCommandWire.decode(wire))
        assertEquals(HostedPeerRefreshResult.Timeout, result("""{"ok":false,"error":"timeout"}"""))
        assertEquals(HostedPeerRefreshResult.Cancelled, result("""{"ok":false,"error":"stale_owner"}"""))
        assertEquals(HostedPeerRefreshResult.Failure, result("""{"ok":false,"error":"busy"}"""))
        assertEquals(HostedPeerRefreshResult.Failure, result(null))
    }
}
