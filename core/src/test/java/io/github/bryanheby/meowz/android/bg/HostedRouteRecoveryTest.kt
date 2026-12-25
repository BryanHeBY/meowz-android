package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostedRouteRecoveryTest {
    private fun recovery() = HostedRouteRecovery(HostedBootRoute(1UL, 7UL, "a".repeat(64)))

    @Test
    fun longOfflineWaitStartsOnlyWhenPhysicalNetworkReturns() = runTest {
        val network = MutableStateFlow<String?>(null)
        val calls = mutableListOf<String>()
        val job = launch {
            recovery().run(network, { testScheduler.currentTime }) { path, retire ->
                assertFalse(retire)
                calls += path
                true
            }
        }
        advanceTimeBy(120_000)
        assertTrue(calls.isEmpty())
        assertTrue(job.isActive)
        network.value = "wifi"
        runCurrent()
        assertEquals(listOf("wifi"), calls)
        assertTrue(job.isCompleted)
    }

    @Test
    fun onlineHandshakeTimeoutRetiresPreviewAndBacksOffBeforeRetry() = runTest {
        val network = MutableStateFlow<String?>("wifi")
        val retirements = mutableListOf<Long>()
        val job = launch {
            recovery().run(network, { testScheduler.currentTime }) { _, retire ->
                val now = testScheduler.currentTime
                if (retire) retirements += now
                !retire && now >= 31_000
            }
        }
        advanceTimeBy(30_001)
        assertEquals(listOf(30_000L), retirements)
        assertTrue(job.isActive)
        advanceTimeBy(1_000)
        assertTrue(job.isCompleted)
    }

    @Test
    fun userCancellationWhileOfflineDoesNotResurrectOnNewNetwork() = runTest {
        val network = MutableStateFlow<String?>(null)
        val request = recovery()
        val job = launch {
            request.run(network, { testScheduler.currentTime }) { _, _ ->
                error("Cancelled RT recovery must not start an attachment")
            }
        }
        runCurrent()
        request.cancel()
        runCurrent()
        assertTrue(job.isCompleted)
        network.value = "wifi"
        runCurrent()
    }

    @Test
    fun replacementNetworkStartsWithItsOwnHandshakeWindow() = runTest {
        val network = MutableStateFlow<String?>("wifi")
        val job = launch {
            recovery().run(network, { testScheduler.currentTime }) { path, retire ->
                assertFalse(retire)
                path == "cellular" && testScheduler.currentTime == 31_000L
            }
        }
        advanceTimeBy(29_900)
        network.value = null
        advanceTimeBy(100)
        runCurrent()
        advanceTimeBy(1_000)
        assertTrue(job.isActive)
        network.value = "cellular"
        runCurrent()
        assertTrue(job.isCompleted)
    }
}
