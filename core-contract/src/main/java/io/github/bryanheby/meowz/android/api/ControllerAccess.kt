package io.github.bryanheby.meowz.android.api

import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull

enum class ControllerStatus { Offline, Loading, Ready, Stale, Failed }

data class ControllerSnapshot<T>(
    val session: ControllerSession? = null,
    val status: ControllerStatus = ControllerStatus.Loading,
    val value: T? = null,
    val waitingForProviders: Boolean = false,
)

/** A successful authenticated GET is itself a readiness check for the resource it reads. */
class ControllerAccess(
    val lifecycle: StateFlow<VpnLifecycle>,
) {
    val session: ControllerSession? get() = lifecycle.value.session

    fun isCurrent(session: ControllerSession): Boolean = this.session == session

    fun requireCurrent(session: ControllerSession) {
        if (!isCurrent(session)) throw CancellationException("VPN session changed")
    }

    /**
     * For idempotent reads only. Use a single bounded window for startup/refused
     * sockets. Every attempt belongs to the same session.
     */
    suspend fun <T> read(session: ControllerSession, get: suspend () -> T): T = inSession(session) {
        val result = withTimeoutOrNull(READ_TIMEOUT_MS) {
            var attempt = 0
            while (true) {
                requireCurrent(session)
                try {
                    val value = get()
                    requireCurrent(session)
                    return@withTimeoutOrNull ReadValue(value)
                } catch (e: MeowzAndroidApiException) {
                    val backoff = READ_DELAYS.getOrNull(attempt++) ?: throw e
                    if (!retryTransport(session, e, backoff)) throw e
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("read loop completed")
        } ?: throw MeowzAndroidApiException.Unreachable(IOException("controller read timed out"))
        result.value
    }

    /** Dispatches a mutation once and ignores an answer from a superseded session. */
    suspend fun <T> write(session: ControllerSession, mutate: suspend () -> T): T = inSession(session, mutate)

    private suspend fun <T> inSession(session: ControllerSession, operation: suspend () -> T): T = coroutineScope {
        requireCurrent(session)
        val invalidation = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.first { it.session != session }
            this@coroutineScope.cancel("VPN session changed")
        }
        try {
            val result = operation()
            requireCurrent(session)
            result
        } finally {
            invalidation.cancel()
        }
    }

    /** Also used by the logs handshake. */
    suspend fun retryTransport(session: ControllerSession, error: Throwable, backoff: Long): Boolean {
        requireCurrent(session)
        when {
            error is MeowzAndroidApiException.Unreachable ||
                (error is IOException && error !is MeowzAndroidApiException) -> {
                delay(backoff)
                requireCurrent(session)
                return true
            }
            else -> return false
        }
    }

    /**
     * Maintains the last successful read within one attachment. Only a configured
     * provider awaiting its first update earns additional reads.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T : Any> observe(
        refreshes: StateFlow<Long> = MutableStateFlow(0L),
        pendingProviders: (T) -> Boolean = { false },
        onFailure: (MeowzAndroidApiException) -> Unit = {},
        get: suspend (ControllerSession) -> T,
    ): Flow<ControllerSnapshot<T>> = lifecycle.flatMapLatest { vpn ->
        val session = vpn.session
        if (session == null) {
            flowOf(ControllerSnapshot(status = vpn.controllerStatus))
        } else {
            var last: T? = null
            var failed = false
            refreshes.transformLatest {
                val pendingDelays = PROVIDER_DELAYS.iterator()
                if (last == null) emit(ControllerSnapshot(session))
                do {
                    val value = try {
                        read(session) { get(session) }
                    } catch (e: MeowzAndroidApiException) {
                        requireCurrent(session)
                        if (!failed) onFailure(e)
                        failed = true
                        val status = if (last == null) ControllerStatus.Failed else ControllerStatus.Stale
                        emit(ControllerSnapshot(session, status, last))
                        break
                    }
                    failed = false
                    last = value
                    val pending = pendingProviders(value)
                    emit(ControllerSnapshot(session, ControllerStatus.Ready, value, pending))
                    if (!pending || !pendingDelays.hasNext()) break
                    delay(pendingDelays.next())
                } while (true)
            }.buffer(0)
        }
    }.buffer(0)

    private data class ReadValue<T>(val value: T)

    private companion object {
        const val READ_TIMEOUT_MS = 6_000L
        val READ_DELAYS = listOf(100L, 200L, 400L, 800L, 1_200L, 1_600L)
        val PROVIDER_DELAYS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
    }
}

val VpnLifecycle.controllerStatus: ControllerStatus
    get() = when (state) {
        ServiceState.Idle, ServiceState.Connecting, ServiceState.Connected -> ControllerStatus.Loading
        ServiceState.Stopped, ServiceState.Stopping -> ControllerStatus.Offline
    }
