package io.github.bryanheby.meowz.android.traffic

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class TrafficReportTest {
    private val original = TrafficReport(
        sort = "bytes", order = "desc", totalRows = 3,
        rows = listOf(TrafficRow("old", upload = 100), TrafficRow("z", requests = 4, lastSeen = 5),
            TrafficRow("a", requests = 2, lastSeen = 5)),
    )

    @Test
    fun `complete offline responses keep unknown activity last in both directions`() {
        for (asc in listOf(false, true)) {
            val report = original.ordered(TrafficOrder(TrafficSort.LastSeen, asc))
            assertEquals(listOf("a", "z", "old"), report.rows.map { it.name })
        }
        assertEquals("z", original.ordered(TrafficOrder(TrafficSort.Requests)).rows.first().name)
        assertEquals("a", original.ordered(TrafficOrder(TrafficSort.Name, true)).rows.first().name)
    }

    @Test
    fun `legacy controllers keep byte ranking and missing times`() {
        val legacy = Json.decodeFromString(TrafficReport.serializer(), """{"rows":[{"name":"a"},{"name":"b","download":4}]}""")
        assertFalse(legacy.supportsLastSeen)
        val ordered = legacy.ordered(TrafficOrder(TrafficSort.LastSeen))
        assertEquals("b", ordered.rows.first().name)
        assertEquals(null, ordered.rows.first().lastSeen)
    }

    @Test
    fun `legacy pages are sliced only after sorting every row`() {
        val all = TrafficReport(rows = (1..1000).map {
            TrafficRow(name = "group$it", upload = (1001L - it), requests = it.toLong())
        })
        val page = all.ordered(TrafficOrder(TrafficSort.Requests), limit = 10, start = 20)
        assertEquals("group980", page.rows.first().name)
        assertEquals(1000L, page.totalRows)
        assertEquals(20L, page.offset)
        assertEquals(10, page.rows.size)
    }

    @Test
    fun `a newer response must match requested window even when the sort key matches`() {
        val page = original.copy(totalRows = 6, offset = 3)
        assertEquals(page, page.ordered(TrafficOrder(), limit = 3, start = 3))
        assertThrows(IOException::class.java) { page.ordered(TrafficOrder()) }
    }

    @Test
    fun `never re-sort an incomplete page`() {
        assertThrows(IOException::class.java) {
            original.copy(totalRows = 4).ordered(TrafficOrder(TrafficSort.Name))
        }
    }
}
