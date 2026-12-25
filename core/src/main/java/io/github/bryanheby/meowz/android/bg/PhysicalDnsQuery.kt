package io.github.bryanheby.meowz.android.bg

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Bounds one platform DNS query to the run and physical path that requested it. */
internal object PhysicalDnsQuery {
    fun resolve(
        isCurrent: () -> Boolean,
        cancel: () -> Unit,
        timeoutMillis: Long = 3_000,
        submit: ((ByteArray?) -> Unit) -> Unit,
    ): ByteArray? {
        if (!isCurrent()) return null
        val result = CompletableFuture<ByteArray?>()
        return try {
            submit { answer ->
                result.complete(answer?.takeIf { it.size in 12..4096 && isCurrent() })
            }
            result.get(timeoutMillis, TimeUnit.MILLISECONDS)?.takeIf { isCurrent() }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            result.cancel(false)
            cancel()
        }
    }
}
