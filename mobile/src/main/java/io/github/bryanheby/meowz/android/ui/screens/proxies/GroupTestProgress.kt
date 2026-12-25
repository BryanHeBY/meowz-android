package io.github.bryanheby.meowz.android.ui.screens.proxies

import androidx.compose.runtime.Immutable
import io.github.bryanheby.meowz.android.api.GroupDelayEvent
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import io.github.bryanheby.meowz.android.api.ProxyHistory

/** What a node row's latency badge shows. */
@Immutable
sealed interface NodeDelay {
    /** Never probed: the engine holds no history for it. */
    data object Untested : NodeDelay

    /** Queued or in flight in a running group test. */
    data object Testing : NodeDelay

    data class Measured(val ms: Int) : NodeDelay

    /** The controller reported a timeout for this member's probe. */
    data object TimedOut : NodeDelay

    data object Failed : NodeDelay

    companion object {
        fun of(delayMs: Int): NodeDelay = if (delayMs > 0) Measured(delayMs) else Failed

        /**
         * History uses zero for both timeouts and other failures. Only a
         * live probe response identifies a timeout specifically.
         */
        fun fromHistory(history: List<ProxyHistory>): NodeDelay =
            history.lastOrNull()?.let { of(it.delay) } ?: Untested
    }
}

/**
 * One group's running latency test: every member starts out [NodeDelay.Testing]
 * and is replaced by its result as it lands.
 */
data class GroupTestProgress(
    val delays: Map<String, NodeDelay>,
    val running: Boolean = true,
    val retestFailed: Boolean = false,
    internal val generation: Any = Any(),
) {
    val total: Int get() = delays.size
    val completed: Int get() = delays.values.count { it != NodeDelay.Testing }

    /** Share of members with a result, for a determinate indicator. */
    val fraction: Float get() = if (total == 0) 0f else completed.toFloat() / total

    /**
     * Records [result]. A name outside this run, or one already reported, is
     * ignored, so a stray late result can never overwrite a fresh one.
     */
    fun withEvent(event: GroupDelayEvent): GroupTestProgress {
        if (!running) return this
        return when (event) {
            is GroupDelayEvent.Member -> withDelay(event.value.name, NodeDelay.of(event.value.delayMs))
            is GroupDelayEvent.MemberFailed -> withDelay(
                event.name,
                if ((event.error as? MeowzAndroidApiException.Http)?.code == 504) NodeDelay.TimedOut else NodeDelay.Failed,
            )
            is GroupDelayEvent.RetestFailed -> copy(retestFailed = true)
        }
    }

    private fun withDelay(name: String, delay: NodeDelay): GroupTestProgress =
        if (delays[name] == NodeDelay.Testing) copy(delays = delays + (name to delay)) else this

    fun finish(): GroupTestProgress = copy(running = false)

    companion object {
        fun start(members: List<String>): GroupTestProgress =
            GroupTestProgress(members.associateWith { NodeDelay.Testing })
    }
}

/**
 * Applies per-member results from the latest batch. A list reload can update
 * selection and membership, but its history cannot replace those results.
 */
internal fun List<ProxyGroupUi>.withTests(
    tests: Map<String, GroupTestProgress>,
): List<ProxyGroupUi> {
    if (tests.isEmpty()) return this
    return map { group ->
        val progress = tests[group.name] ?: return@map group
        group.copy(
            testProgress = progress.fraction.takeIf { progress.running },
            testRetestFailed = progress.retestFailed,
            // A member added by a reload mid-test keeps its loaded state.
            nodes = group.nodes.map { node ->
                val result = progress.delays[node.name]
                    ?.takeIf { progress.running || it != NodeDelay.Testing }
                if (result == null) node else node.copy(delay = result)
            }.sortedForGroup(group.type),
        )
    }
}

/**
 * URL-test groups are presented in the order users care about most: the
 * fastest measured member first. Failed and untested members stay available
 * at the end, while ties retain the engine's order.
 */
internal fun List<ProxyNodeUi>.sortedForGroup(type: String): List<ProxyNodeUi> {
    if (!type.equals("URLTest", ignoreCase = true)) return this

    return sortedWith { left, right ->
        val leftDelay = left.delay.sortKey()
        val rightDelay = right.delay.sortKey()
        when {
            leftDelay.first != rightDelay.first -> leftDelay.first.compareTo(rightDelay.first)
            leftDelay.second != rightDelay.second -> leftDelay.second.compareTo(rightDelay.second)
            else -> 0
        }
    }
}

private fun NodeDelay.sortKey(): Pair<Int, Int> = when (this) {
    is NodeDelay.Measured -> 0 to ms
    NodeDelay.TimedOut, NodeDelay.Failed -> 1 to 0
    NodeDelay.Testing, NodeDelay.Untested -> 2 to 0
}
