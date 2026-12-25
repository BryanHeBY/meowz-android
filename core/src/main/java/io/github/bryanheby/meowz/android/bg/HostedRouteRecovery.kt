package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One request to recover a previously approved RT route. An offline wait has
 * no handshake deadline and starts no worker. Online attempts are bounded
 * and back off while waiting for a new signed configuration.
 */
internal class HostedRouteRecovery(val approval: HostedBootRoute) {
    val network get() = approval.network
    private val cancelled = MutableStateFlow(false)

    fun cancel() { cancelled.value = true }

    suspend fun <Path : Any> run(
        physical: StateFlow<Path?>,
        elapsedMillis: () -> Long,
        advance: suspend (path: Path, retirePreview: Boolean) -> Boolean,
    ) {
        val changes = combine(physical, cancelled, ::Pair)
        var previous: Path? = null
        var deadline = 0L
        var backoff = INITIAL_BACKOFF_MS
        while (true) {
            val (path, stopped) = changes.first { (path, stopped) -> path != null || stopped }
            if (stopped || path == null) return
            if (path != previous) {
                previous = path
                deadline = elapsedMillis() + HANDSHAKE_WINDOW_MS
                backoff = INITIAL_BACKOFF_MS
            }
            val expired = elapsedMillis() >= deadline
            if (advance(path, expired)) return
            withTimeoutOrNull(if (expired) backoff else POLL_MS) {
                changes.first { (next, stopped) -> stopped || next != path }
            }
            if (expired) {
                deadline = elapsedMillis() + HANDSHAKE_WINDOW_MS
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }

    private companion object {
        const val HANDSHAKE_WINDOW_MS = 30_000L
        const val POLL_MS = 250L
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
    }
}
