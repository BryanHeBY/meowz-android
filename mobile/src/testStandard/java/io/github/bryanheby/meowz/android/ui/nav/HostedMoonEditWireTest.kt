package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.rusttier.android.ui.MoonEditFailure

class HostedMoonEditWireTest {
    @Test fun retrySubmitsOnlyItsOwnTokenAndKeepsTheConfirmedDefinition() {
        val selected = """{"id":"000000123456789a","token":"new","definition":"00ff7f","remove":false}"""
        val all = """[{"id":"000000123456789b","token":"other"},$selected]"""
        val retry = HostedMoonEditWire.pending(all, "000000123456789a").single()
        assertEquals("new", retry.token)
        assertEquals(Json.parseToJsonElement("[$selected]"), retry.args)
        assertEquals(2, HostedMoonEditWire.pending(all).size)
    }

    @Test fun aRemovalRequiresItsOwnAckAndAnActualReadback() {
        fun outcome(payload: String): String {
            var result = ""
            HostedMoonEditWire.deliver(
                "new", RustTierTrialUiCommandWire.decode("""{"ok":true,"value":$payload}"""),
                confirm = { token, entries -> result = "$token $entries"; true },
                reject = { _, reason -> result = reason.code },
            )
            return result
        }
        assertEquals("new []", outcome("""{"results":{"new":null},"entries":[]}"""))
        assertEquals("unconfirmed", outcome("""{"results":{"old":null},"entries":[]}"""))
        assertEquals("unconfirmed", outcome("""{"results":{"new":null}}"""))
        assertEquals("unconfirmed", outcome("""{"results":{},"entries":[]}"""))
        assertEquals("unconfirmed", outcome("""{"results":{"new":"raw fault"},"entries":[]}"""))
        for (reason in MoonEditFailure.entries) {
            assertEquals(reason.code, outcome("""{"results":{"old":null,"new":"${reason.code}"},"entries":[]}"""))
        }
    }
}
