package io.github.bryanheby.meowz.android.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import timber.log.Timber

/**
 * One member's returned latency. The legacy [GroupDelayTester.test] flow
 * also uses 0 for the engine's timeout or failed dial.
 */
data class MemberDelay(val name: String, val delayMs: Int)

sealed interface GroupDelayEvent {
    data class Member(val value: MemberDelay) : GroupDelayEvent
    data class MemberFailed(val name: String, val error: MeowzAndroidApiException) : GroupDelayEvent
    data class RetestFailed(val error: MeowzAndroidApiException) : GroupDelayEvent
}

/**
 * Latency-tests a group one member at a time, so each result can be shown the
 * moment it lands.
 *
 * `GET /group/{name}/delay` would do it in one call, but that call answers
 * only once the whole batch is done, under one timeout shared by the batch,
 * and leaves out every member that failed or was still probing at the
 * deadline (a bare 504 when none passed). Probing each member through
 * `GET /proxies/{name}/delay` leaves the same trace on the engine side (both
 * endpoints record through `health::probe_and_record`, so a later `/proxies`
 * still shows every result) while reporting each one as it completes. A
 * member that is itself a group is probed through whatever it currently
 * routes to, exactly as the group endpoint does.
 *
 * What the group endpoint does besides probing is replayed around the probes:
 *  - Before: an url-test or fallback group is unpinned (`DELETE
 *    /proxies/{group}`), as the group endpoint does first, so testing hands
 *    the group back to automatic selection.
 *  - After, url-test only: one probe through the group itself. An url-test
 *    group promotes its fastest member lazily, on its next dial, so its `now`
 *    would keep the old pick until a flow happened to pass through. Probing
 *    the group is such a dial, made once every member has a fresh delay.
 *    A fallback group's pick is computed on every read and needs no nudge.
 *
 * Every test run by one instance shares [concurrency] permits, so testing
 * several groups at once still bounds the probes in flight.
 */
class GroupDelayTester(
    private val api: MeowzAndroidApi,
    concurrency: Int = MeowzAndroidApi.PROBE_CONCURRENCY,
    private val timeoutMs: Int = PROBE_TIMEOUT_MS,
) {
    private val limiter = Semaphore(concurrency)

    /**
     * Probes every member of [group] and emits each result as it lands, in
     * completion order. [testUrl] is the group's own health-check URL when it
     * has one, so results match what the group itself measures.
     */
    fun test(
        group: String,
        type: String,
        members: List<String>,
        testUrl: String? = null,
    ): Flow<MemberDelay> = events(group, type, members, testUrl).transform { event ->
        when (event) {
            is GroupDelayEvent.Member -> emit(event.value)
            is GroupDelayEvent.MemberFailed -> {
                val error = event.error
                if (error is MeowzAndroidApiException.Http && (error.code == 503 || error.code == 504)) {
                    emit(MemberDelay(event.name, 0))
                } else {
                    throw error
                }
            }
            is GroupDelayEvent.RetestFailed -> throw event.error
        }
    }

    fun events(
        group: String,
        type: String,
        members: List<String>,
        testUrl: String? = null,
    ): Flow<GroupDelayEvent> = flow {
        val url = testUrl?.takeIf { it.isNotBlank() } ?: MeowzAndroidApi.DELAY_TEST_URL
        if (type == URL_TEST || type == FALLBACK) {
            try {
                api.unfixProxy(group)
            } catch (e: MeowzAndroidApiException) {
                // The probes are still worth running; the pin just stays.
                Timber.w(e, "unpinning %s before a latency test failed", group)
            }
        }
        emitAll(members.distinct().mapBounded(limiter) { name ->
            try {
                GroupDelayEvent.Member(MemberDelay(name, api.testProxyDelay(name, url, timeoutMs)))
            } catch (e: MeowzAndroidApiException) {
                GroupDelayEvent.MemberFailed(name, e)
            }
        })
        if (type == URL_TEST) {
            try {
                limiter.withPermit { api.testProxyDelay(group, url, timeoutMs) }
            } catch (e: MeowzAndroidApiException) {
                emit(GroupDelayEvent.RetestFailed(e))
            }
        }
    }

    companion object {
        /**
         * Per member, and it covers the whole probe: the dial, the proxy's own
         * handshake and the request. mihomo's 5 s group default leaves a cold
         * dial over a mobile network little headroom, so a slow but working
         * node would show as timed out.
         */
        const val PROBE_TIMEOUT_MS = 8_000

        private const val URL_TEST = "URLTest"
        private const val FALLBACK = "Fallback"
    }
}

/**
 * Runs [transform] over every item, at most [limiter]'s permits at a time, and
 * emits each result as soon as it is ready — so one slow item delays only
 * itself, never the results queued behind it. Permits are taken in list
 * order ([Semaphore] is fair), so the head of the list is probed first.
 */
internal fun <T, R> List<T>.mapBounded(
    limiter: Semaphore,
    transform: suspend (T) -> R,
): Flow<R> = channelFlow {
    for (item in this@mapBounded) {
        // Sent outside the permit: a slow collector must not hold up probes.
        launch { send(limiter.withPermit { transform(item) }) }
    }
}
