package io.github.bryanheby.meowz.android.ui.screens.home

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RouteModePersistenceTest {
    @Test fun modeWriteFailureDistinguishesLiveAndStoppedSessions() = runTest {
        val denied: suspend () -> Unit = { throw IOException("disk full") }
        assertEquals(ModePersistence.LiveOnly, persistRouteMode(true, denied))
        assertEquals(ModePersistence.Failed, persistRouteMode(false, denied))
        assertEquals(ModePersistence.Stored, persistRouteMode(true) {})
        try {
            persistRouteMode(true) { throw CancellationException() }
            fail("cancellation swallowed")
        } catch (_: CancellationException) {
            // A superseded operation must not produce a failure notice.
        }
    }
}
