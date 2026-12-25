package io.github.bryanheby.meowz.android.ui.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostedMoonCallSlotTest {
    private data class Call(val id: String)

    @Test fun invalidCurrentReplyClearsTheSlotAndAllowsRetry() {
        val slot = HostedMoonCallSlot<Call>()
        val first = Call("same-id")
        slot.start(first)
        assertEquals(HostedMoonResult.Failed(HostedMoonFailure.NoReceipt), slot.finish(first, null))
        assertNull(slot.active)
        val retry = Call("same-id")
        slot.start(retry)
        val result = HostedMoonResult.Latency(12L)
        assertEquals(result, slot.finish(retry, result))
    }

    @Test fun expiredCallWithSameIdCannotClearTheCurrentCall() {
        val slot = HostedMoonCallSlot<Call>()
        val old = Call("same-id")
        val current = old.copy()
        slot.start(old)
        check(slot.clear(old))
        slot.start(current)
        assertNull(slot.finish(old, null))
        check(slot.active === current)
        val timeout = HostedMoonResult.Failed(HostedMoonFailure.Timeout)
        assertEquals(timeout, slot.finish(current, timeout))
        assertNull(slot.active)
    }
}
