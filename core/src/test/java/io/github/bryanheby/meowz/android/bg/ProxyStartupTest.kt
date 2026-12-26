package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProxyStartupTest {
    @Test fun validationRefusalAndNativeFailureUseDifferentReceipts() = runTest {
        for (native in listOf(true, false)) {
            val events = mutableListOf<String>()
            val result = startCheckedProxy(
                "Z",
                validate = { native || it == "Y" },
                current = { true },
                start = {
                    events += "start $it"
                    if (it == "Z") error("start failed")
                },
                retire = { events += "retire"; true },
                restore = { failed -> events += "restore $failed"; "Y" },
            )
            assertEquals("Y", result)
            assertEquals(if (native) listOf("start Z", "retire", "restore true", "start Y")
                else listOf("restore false", "start Y"), events)
        }
    }

    @Test fun cancelledStaleAndUnretiredCandidatesCannotStartAnotherEngine() {
        for (reason in listOf("cancelled", "stale", "pending")) {
            var current = true
            var starts = 0
            var writes = 0
            assertThrows(Exception::class.java) {
                kotlinx.coroutines.runBlocking {
                    startCheckedProxy(
                        "Z", validate = { true }, current = { current },
                        start = {
                            starts++
                            if (reason == "cancelled") throw CancellationException()
                            if (reason == "stale") current = false
                            error("failed")
                        },
                        retire = { reason != "pending" },
                        restore = { writes++; "Y" },
                    )
                }
            }
            assertEquals(1, starts)
            assertEquals(0, writes)
        }
    }

    @Test fun retryIsBoundedAndFailureOfTheRestoredCandidateIsReported() {
        val started = mutableListOf<String>()
        assertThrows(ProxyStartupFailure::class.java) {
            kotlinx.coroutines.runBlocking {
                startCheckedProxy(
                    "Z", validate = { true }, current = { true },
                    start = { started += it; error("failed") },
                    retire = { true }, restore = { "Y" },
                )
            }
        }
        assertEquals(listOf("Z", "Y"), started)
    }
}
