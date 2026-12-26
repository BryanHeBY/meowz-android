package org.rusttier.android.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProfileStoreTest {
    private val a = Profile("0000000000000001", "A")
    private val b = Profile("0000000000000002", "B")
    private var disk = "[]"
    private fun open() = LocalProfileStore({ disk }, { disk = it })

    @Test
    fun editsOnAnotherNetworkSurviveAnOutstandingRemoval() = runBlocking {
        val store = open()
        store.save(a)
        store.save(b)
        val opened = checkNotNull(store.find(a.id))
        val result = CompletableDeferred<Boolean>()
        val removal = async(start = CoroutineStart.UNDISPATCHED) {
            store.removeIfCurrent(opened) { result.await() }
        }
        assertFalse(store.removeIfCurrent(opened) { error("duplicate removal reached backend") })
        val edited = b.copy(title = "Updated")
        store.save(edited)
        result.complete(true)
        assertTrue(removal.await())
        assertEquals(listOf(edited), store.entries.value)
        assertEquals(store.entries.value, open().entries.value)
    }

    @Test
    fun oldActionCannotDeleteAReaddedNetworkEvenWithTheSameObjectAndContent() = runBlocking {
        val store = open()
        store.save(a)
        val opened = checkNotNull(store.find(a.id))
        assertFalse(store.removeIfCurrent(opened) {
            store.remove(a.id)
            store.save(opened)
            true
        })
        assertNotSame(opened, store.find(a.id))
        assertFalse(store.removeIfCurrent(opened) { error("obsolete action reached backend") })
        assertEquals(listOf(a), open().entries.value)
    }

    @Test
    fun equalSaveDuringRemovalAndFailedOrCancelledAttemptCanBeRetried() = runBlocking {
        val store = open()
        store.save(a)
        val opened = checkNotNull(store.find(a.id))
        assertFalse(store.removeIfCurrent(opened) {
            store.save(a.copy())
            true
        })
        // StateFlow can retain the old instance on an equal-value save.
        val current = checkNotNull(store.find(a.id))
        assertFalse(store.removeIfCurrent(current) { false })
        val pending = CompletableDeferred<Boolean>()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            store.removeIfCurrent(current) { pending.await() }
        }
        cancelled.cancelAndJoin()
        assertSame(current, store.find(a.id))
        assertTrue(store.removeIfCurrent(current) { true })
        assertTrue(open().entries.value.isEmpty())
    }

    @Test
    fun concurrentSavesPublishTheSameCompleteListOnDiskAndInMemory() {
        val store = open()
        val workers = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val results = (0..1).map { worker ->
                workers.submit {
                    start.await()
                    repeat(16) { index ->
                        val id = (index * 2 + worker + 1).toString(16).padStart(16, '0')
                        store.save(Profile(id, id))
                    }
                }
            }
            start.countDown()
            results.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(32, store.entries.value.size)
            assertEquals(store.entries.value, open().entries.value)
        } finally {
            workers.shutdownNow()
        }
    }
}
