package io.github.bryanheby.meowz.android.ui.screens.traffic

import io.github.bryanheby.meowz.android.contract.MeowzTrafficHistoryStore
import io.github.bryanheby.meowz.android.contract.TrafficPeriods
import io.github.bryanheby.meowz.android.repo.TrafficTotals
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TrafficUsageTest {
    @Test fun unreadableTotalsKeepLastGoodSnapshotUntilSuccessfulRetry() = runBlocking {
        var readable = false
        val history = object : MeowzTrafficHistoryStore {
            override suspend fun prune(keepDays: Long) = Unit
            override suspend fun today(): TrafficTotals = error("unexpected separate read")
            override suspend fun thisMonth(): TrafficTotals = error("unexpected separate read")
            override suspend fun periods(): TrafficPeriods {
                check(readable)
                return TrafficPeriods(TrafficTotals(1, 3), TrafficTotals(5, 8))
            }
        }
        val first = TrafficUiState().readUsage(history)
        assertFalse(first.loaded)
        assertTrue(first.readFailed)
        readable = true
        val good = first.readUsage(history)
        assertTrue(good.loaded)
        assertEquals(13L, good.thisMonth.total)
        readable = false
        assertEquals(good.copy(readFailed = true), good.readUsage(history))
    }
}
