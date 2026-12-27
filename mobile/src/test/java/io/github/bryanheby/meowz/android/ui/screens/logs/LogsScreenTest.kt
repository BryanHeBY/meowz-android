package io.github.bryanheby.meowz.android.ui.screens.logs

import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LogsScreenTest {
    @Test
    fun `direction switches the live edge without reversing the source`() {
        val first = LogEntry(payload = "first")
        val last = LogEntry(payload = "last")
        val state = LogsUiState().receive(first).receive(last)
        fun visible(order: LogOrder): List<LogEntry> {
            val rows = state.logs.indices.map(state::row)
            return if (order.reverseLayout) rows.reversed() else rows
        }
        val bottom = LogOrder.restore(null)
        assertEquals(LogOrder.NewestAtBottom, bottom)
        assertEquals(bottom, LogOrder.restore("unknown"))
        assertEquals(listOf(first, last), visible(bottom))
        val top = LogOrder.restore(bottom.toggle().name)
        assertEquals(listOf(last, first), visible(top))
        assertEquals(last, state.row(0))
        assertEquals(listOf(first, last), state.logs)
        assertEquals(bottom, top.toggle())
    }

    @Test
    fun `identical events advance even after 500 rows and keep surviving scroll keys`() {
        val event = LogEntry(type = "INFO", payload = "same", time = "2026-12-27T03:00:00Z")
        var full = LogsUiState()
        repeat(500) { full = full.receive(event) }
        val next = full.receive(event)
        assertEquals(500, next.logs.size)
        assertEquals(full.logs, next.logs)
        assertNotEquals(full, next)
        assertNotEquals(full.rowKey(0), next.rowKey(0))
        assertEquals(500, next.logs.indices.map(next::rowKey).toSet().size)
        for (i in 0 until full.logs.lastIndex) assertEquals(full.rowKey(i), next.rowKey(i + 1))
    }

    @Test
    fun `upgrade and reconnect markers never manufacture log entries or shift their identity`() {
        val connected = LogsUiState().receive(null)
        assertEquals(ControllerStatus.Ready, connected.status)
        assertEquals(emptyList<LogEntry>(), connected.logs)
        val original = connected.receive(LogEntry(payload = "line"))
        val reconnected = original.copy(status = ControllerStatus.Stale).receive(null)
        assertEquals(original, reconnected)
        val reset = LogsUiState(newestId = original.newestId).receive(LogEntry(payload = "line"))
        assertNotEquals(original.rowKey(0), reset.rowKey(0))
    }
}
