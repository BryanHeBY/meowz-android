package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhysicalDnsQueryTest {
    private val answer = ByteArray(12) { 7 }

    private class Run {
        val epochs = PhysicalNetworkEpochs<String>().apply { select("wifi") }
        val path = requireNotNull(epochs.current)
        var submitted = 0
        var cancelled = 0

        fun query(
            timeoutMillis: Long = 1_000,
            platform: ((ByteArray?) -> Unit) -> Unit,
        ) = PhysicalDnsQuery.resolve(
            isCurrent = { epochs.isCurrent(path) },
            cancel = { cancelled++ },
            timeoutMillis = timeoutMillis,
        ) { complete ->
            submitted++
            platform(complete)
        }
    }

    @Test
    fun currentPathCanCompleteOneUnderlayQuery() {
        val run = Run()
        assertArrayEquals(answer, run.query { complete -> complete(answer) })
        assertEquals(1, run.submitted)
        assertEquals(1, run.cancelled)
    }

    @Test
    fun invalidationBeforeSubmissionMakesNoUnderlayCall() {
        val run = Run()
        run.epochs.selecting("cell")
        assertNull(run.query { error("stale query submitted") })
        assertEquals(0, run.submitted)
    }

    @Test
    fun lateReplyAfterRevokeIsDroppedAndNeverResubmitted() {
        val run = Run()
        assertNull(run.query { complete ->
            run.epochs.retire()
            complete(answer)
        })
        assertEquals(1, run.submitted)
        assertEquals(1, run.cancelled)
    }

    @Test
    fun completedReplyCannotCrossPhysicalGenerationEvenWhenWifiHandleReturns() {
        val run = Run()
        assertNull(run.query { complete ->
            complete(answer)
            run.epochs.select(null)
            run.epochs.select("wifi")
        })
        assertEquals(1, run.submitted)
        assertEquals(1, run.cancelled)
        val current = requireNotNull(run.epochs.current)
        assertArrayEquals(answer, PhysicalDnsQuery.resolve(
            isCurrent = { run.epochs.isCurrent(current) },
            cancel = {},
        ) { complete -> complete(answer) })
    }

    @Test
    fun timedOutCallbackCannotCompleteASuccessorRunWithTheSameNumericEpoch() {
        val first = Run()
        lateinit var lateReply: (ByteArray?) -> Unit
        assertNull(first.query(timeoutMillis = 0) { complete -> lateReply = complete })
        first.epochs.retire()
        val next = Run()
        assertEquals(first.path.dnsEpoch, next.path.dnsEpoch)
        val nextAnswer = ByteArray(12) { 8 }
        assertArrayEquals(nextAnswer, next.query { complete ->
            lateReply(answer)
            complete(nextAnswer)
        })
        assertEquals(1, first.submitted)
        assertEquals(1, first.cancelled)
        assertEquals(1, next.submitted)
    }
}
