package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.delay

/** The shared TUN stays with its current reader while the proxy queue is replaced. */
internal class HostedProxyQueueRecovery(
    var attachment: Long,
    private val budget: Budget = Budget(),
) {
    /** A newly adopted reader may exit before this coroutine finishes. Only
     * deduplicate notices for the attachment that is still marked failed. */
    fun handlesFailure(attachment: Long, failedAttachment: Long?): Boolean =
        this.attachment == attachment && failedAttachment == attachment

    /** Owned by one installation and engine, rather than by an individual failed queue. */
    class Budget(private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L }) {
        private var path: Any? = null
        private var attempts = 0
        private var restoredAt: Long? = null

        internal fun beginRecovery() {
            // Measure the healthy interval up to the next failure, never the time
            // spent waiting offline or trying to replace a failed queue.
            if (restoredAt?.let { nowMillis() - it >= 30_000 } == true) attempts = 0
            restoredAt = null
        }

        internal fun reserveAttempt(currentPath: Any): Int? {
            if (path != currentPath) {
                path = currentPath
                attempts = 0
            }
            if (attempts >= MAX_ATTEMPTS) return null
            return ++attempts
        }

        internal fun restored() {
            restoredAt = nowMillis()
        }
    }

    /** False means replacement repeatedly failed on the same usable physical path. */
    suspend fun <Path : Any> run(
        isCurrent: () -> Boolean,
        awaitPath: suspend () -> Path?,
        currentPath: () -> Path?,
        replace: suspend (Path) -> Boolean,
    ): Boolean {
        if (!isCurrent()) return true
        budget.beginRecovery()
        while (isCurrent()) {
            val path = awaitPath()
            if (!isCurrent()) return true
            if (path == null) {
                // No physical path: keep the user's request, but do not open a queue.
                delay(250)
                continue
            }
            if (currentPath() != path) {
                delay(250)
                continue
            }
            val attempt = budget.reserveAttempt(path) ?: return false
            val restored = replace(path)
            if (!isCurrent()) return true
            if (restored) {
                if (currentPath() == path) budget.restored()
                return true
            }
            if (currentPath() != path) continue
            if (attempt >= MAX_ATTEMPTS) return false
            delay(250L * attempt)
        }
        return true
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
