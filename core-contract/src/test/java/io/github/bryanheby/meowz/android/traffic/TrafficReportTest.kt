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
    fun `legacy name ordering matches SQLite UTF-8 NOCASE then BINARY across pages`() {
        // UTF-16 orders the emoji's leading surrogate before the fullwidth A.
        // SQLite uses UTF-8 and only folds the ASCII letters in this fixture.
        val names = listOf("😀", "😀a", "Ａ", "😀A", "Z", "a", "A", "Ä", "ä")
        val report = TrafficReport(rows = names.map { TrafficRow(it) })
        val ascending = listOf("A", "a", "Z", "Ä", "ä", "Ａ", "😀", "😀A", "😀a")
        for (asc in listOf(true, false)) {
            val order = TrafficOrder(TrafficSort.Name, asc)
            val pages = (names.indices step 3).flatMap { report.ordered(order, limit = 3, start = it).rows }
            assertEquals(if (asc) ascending else ascending.reversed(), pages.map { it.name })
        }
    }

    @Test
    fun `numeric ties use ascending SQLite binary names in both directions`() {
        val rows = listOf("😀", "Ａ", "a", "Z").map { TrafficRow(it, requests = 1, upload = 5) }
        val legacy = TrafficReport(rows = rows)
        val timed = legacy.copy(
            rows = rows.map { it.copy(lastSeen = 123) },
            sort = "bytes", order = "desc", totalRows = 4,
        )
        for (sort in listOf(TrafficSort.Bytes, TrafficSort.Requests, TrafficSort.LastSeen)) {
            val report = if (sort == TrafficSort.LastSeen) timed else legacy
            for (asc in listOf(true, false)) {
                val sorted = report.ordered(TrafficOrder(sort, asc))
                assertEquals(listOf("Z", "a", "Ａ", "😀"), sorted.rows.map { it.name })
            }
        }
    }

    @Test
    fun `a partial or invalid ordering echo never identifies an old full report`() {
        val malformed = listOf(
            TrafficReport(sort = "bytes"),
            TrafficReport(order = "asc"),
            TrafficReport(totalRows = 0),
            TrafficReport(rows = listOf(TrafficRow("a", lastSeen = 123))),
            original.copy(sort = "unknown"),
            original.copy(order = "unknown"),
        )
        for (report in malformed) {
            assertThrows(IOException::class.java) { report.ordered(TrafficOrder()) }
        }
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
