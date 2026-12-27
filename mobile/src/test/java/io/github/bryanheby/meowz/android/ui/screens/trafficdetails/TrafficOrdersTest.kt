package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficOrdersTest {
    @Test
    fun `fresh pages persist both directions separately and discard malformed choices`() {
        val storage = mutableMapOf("Detail" to "LastSeen:garbage", "Overview" to "future:true", "Home" to "Name:true")
        fun load() = TrafficOrders(storage::get) { key, value -> storage[key] = value }
        val prefs = load()
        assertEquals(TrafficOrder(), prefs.observe(TrafficPage.Overview).value)
        assertEquals(TrafficOrder(TrafficSort.LastSeen), prefs.observe(TrafficPage.Detail).value)
        assertEquals(TrafficOrder(), prefs.observe(TrafficPage.Home).value)
        for (sort in TrafficSort.entries) {
            val primary = TrafficOrder().select(sort)
            assertEquals(sort == TrafficSort.Name, primary.ascending)
            val reverse = primary.copy(ascending = !primary.ascending)
            prefs.select(TrafficPage.Overview, primary)
            prefs.select(TrafficPage.Detail, reverse)
            val reopened = load()
            assertEquals(primary, reopened.observe(TrafficPage.Overview).value)
            assertEquals(reverse, reopened.observe(TrafficPage.Detail).value)
            assertEquals(reverse, reverse.select(sort))
        }
    }

    @Test
    fun `last seen handles unknown skew relative and exact local instants without guessing seconds`() {
        val instant = Instant.parse("2026-12-27T16:15:18.123Z").toEpochMilli()
        val local = ZoneOffset.ofHours(8)
        fun format(time: Long?) = trafficAccessTime(
            time, instant, "unknown", "now", { seen, reference -> "${reference - seen}ms" }, local,
        )
        assertEquals("unknown", format(null))
        assertEquals("unknown", format(0L))
        assertEquals("unknown", format(-1L))
        assertEquals("now", format(instant - 59_999))
        assertEquals("60000ms", format(instant - 60_000))
        assertEquals("12-27 00:15", format(instant - 86_400_000))
        assertEquals("12-28 00:16", format(instant + 60_000))
        assertEquals("2026-12-28 00:15:18.123 +08:00", trafficExactTime(instant, local))
        assertEquals("2026-12-27 16:15:18.123 Z", trafficExactTime(instant, ZoneOffset.UTC))
    }
}
