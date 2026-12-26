package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** The native queue is usable only after its wake descriptor has moved to the reader. */
internal class HostedProxyQueueAdoption {
    private val completed = CompletableDeferred<Boolean>()
    @Volatile var result: Boolean? = null
        private set

    suspend fun await(timeoutMs: Long): Boolean? = withTimeoutOrNull(timeoutMs) { completed.await() }

    // The reader's state lock serializes all writers to this receipt.
    fun finish(adopted: Boolean) {
        check(result == null)
        result = adopted
        completed.complete(adopted)
    }
}

/**
 * Single replacement slot. The reader's state lock must surround every operation.
 * Successful staging transfers ownership of the wake descriptor to the reader.
 */
internal class HostedProxyQueueStaging<Queue : Any>(
    private val receipt: (Queue) -> HostedProxyQueueAdoption,
    private val closeWake: (Queue) -> Unit,
) {
    private var pending: Queue? = null

    fun stage(queue: Queue, signal: () -> Unit): Boolean {
        if (pending != null || receipt(queue).result != null) return false
        pending = queue
        try {
            signal()
        } catch (_: Exception) {
            // The reader cannot adopt while the caller still holds its state lock.
            pending = null
            return false
        }
        return true
    }

    fun adopt(install: (Queue) -> Boolean) {
        val queue = pending ?: return
        pending = null
        val installed = try {
            install(queue)
        } catch (failure: Throwable) {
            reject(queue)
            throw failure
        }
        if (installed) receipt(queue).finish(true) else reject(queue)
    }

    /** If adoption already won the race, the caller must keep tracking the native queue. */
    fun cancel(queue: Queue): Boolean {
        if (pending === queue) rejectPending()
        return receipt(queue).result == true
    }

    fun rejectPending() {
        val queue = pending ?: return
        pending = null
        reject(queue)
    }

    private fun reject(queue: Queue) {
        try {
            closeWake(queue)
        } finally {
            receipt(queue).finish(false)
        }
    }
}
