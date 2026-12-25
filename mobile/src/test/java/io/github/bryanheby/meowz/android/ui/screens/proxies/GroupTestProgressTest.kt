package io.github.bryanheby.meowz.android.ui.screens.proxies

import io.github.bryanheby.meowz.android.api.GroupDelayEvent
import io.github.bryanheby.meowz.android.api.MemberDelay
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import io.github.bryanheby.meowz.android.api.ProxyHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class GroupTestProgressTest {

    @Test
    fun `a fresh run shows every member as testing`() {
        val progress = GroupTestProgress.start(listOf("a", "b", "c"))

        assertEquals(listOf(NodeDelay.Testing, NodeDelay.Testing, NodeDelay.Testing), progress.delays.values.toList())
        assertEquals(0, progress.completed)
        assertEquals(3, progress.total)
        assertEquals(0f, progress.fraction)
    }

    @Test
    fun `results fill in one member at a time with actual failure types`() {
        val progress = GroupTestProgress.start(listOf("a", "b", "c"))
            .withResult(MemberDelay("b", 120))
            .withEvent(failed("c", 504))

        assertEquals(
            mapOf("a" to NodeDelay.Testing, "b" to NodeDelay.Measured(120), "c" to NodeDelay.TimedOut),
            progress.delays,
        )
        assertEquals(2, progress.completed)
        assertEquals(2f / 3, progress.fraction)
        // Rows stay in the group's order, not the order results land in.
        assertEquals(listOf("a", "b", "c"), progress.delays.keys.toList())
    }

    @Test
    fun `stray results are ignored`() {
        val progress = GroupTestProgress.start(listOf("a")).withResult(MemberDelay("a", 80))

        // Already reported, or not part of this run (e.g. left over from a superseded one).
        assertSame(progress, progress.withResult(MemberDelay("a", 0)))
        assertSame(progress, progress.withResult(MemberDelay("zz", 10)))
    }

    @Test
    fun `an empty group reports no progress rather than dividing by zero`() {
        assertEquals(0f, GroupTestProgress.start(emptyList()).fraction)
    }

    @Test
    fun `history tells untested from timed out`() {
        assertEquals(NodeDelay.Untested, NodeDelay.fromHistory(emptyList()))
        assertEquals(NodeDelay.Failed, NodeDelay.fromHistory(listOf(history(90), history(0))))
        assertEquals(NodeDelay.Measured(45), NodeDelay.fromHistory(listOf(history(0), history(45))))
    }

    @Test
    fun `a running test is laid over its own group only`() {
        val loaded = listOf(
            group("Proxy", node("a", NodeDelay.Measured(300)), node("b", NodeDelay.Untested), node("new")),
            group("Other", node("a", NodeDelay.Measured(300))),
        )
        val tests = mapOf(
            "Proxy" to GroupTestProgress.start(listOf("a", "b")).withResult(MemberDelay("a", 75)),
        )

        val shown = loaded.withTests(tests)

        assertEquals(0.5f, shown[0].testProgress)
        assertEquals(
            listOf(NodeDelay.Measured(75), NodeDelay.Testing, NodeDelay.Untested),
            shown[0].nodes.map { it.delay },
        )
        // A group with no test running is passed through untouched.
        assertSame(loaded[1], shown[1])
        assertNull(shown[1].testProgress)
    }

    @Test
    fun `no running tests leaves the loaded list as is`() {
        val loaded = listOf(group("Proxy", node("a")))

        assertSame(loaded, loaded.withTests(emptyMap()))
    }

    @Test
    fun `url-test nodes are ordered by delay with failures and untested last`() {
        val group = ProxyGroupUi(
            name = "Auto",
            type = "URLTest",
            now = "slow",
            nodes = listOf(
                node("slow", NodeDelay.Measured(320)),
                node("fast", NodeDelay.Measured(80)),
                node("failed", NodeDelay.TimedOut),
                node("never", NodeDelay.Untested),
                node("same-delay", NodeDelay.Measured(80)),
            ),
        )

        assertEquals(
            listOf("fast", "same-delay", "slow", "failed", "never"),
            group.nodes.sortedForGroup(group.type).map { it.name },
        )
    }

    @Test
    fun `running url-test results reorder rows while preserving ties`() {
        val group = ProxyGroupUi(
            name = "Auto",
            type = "URLTest",
            now = "slow",
            nodes = listOf(
                node("slow", NodeDelay.Testing),
                node("fast", NodeDelay.Testing),
                node("same-delay", NodeDelay.Testing),
            ),
        )
        val tests = mapOf(
            "Auto" to GroupTestProgress.start(listOf("slow", "fast", "same-delay"))
                .withResult(MemberDelay("slow", 320))
                .withResult(MemberDelay("fast", 80))
                .withResult(MemberDelay("same-delay", 80)),
        )

        assertEquals(
            listOf("fast", "same-delay", "slow"),
            listOf(group).withTests(tests).single().nodes.map { it.name },
        )
    }

    @Test
    fun `completion and a fresh list keep partial results and only remove loading`() {
        val groups = listOf(group("Proxy", node("a", NodeDelay.Failed), node("b"), node("c")))
        val complete = GroupTestProgress.start(listOf("a", "b", "c", "late"))
            .withResult(MemberDelay("a", 2470))
            .withEvent(failed("b", 503))
            .withEvent(failed("c", 504))
            .withEvent(GroupDelayEvent.RetestFailed(MeowzAndroidApiException.Http("retest", 504)))
            .finish()
        val refreshed = groups.withTests(mapOf("Proxy" to complete)).single()
        assertEquals(listOf(NodeDelay.Measured(2470), NodeDelay.Failed, NodeDelay.TimedOut), refreshed.nodes.map { it.delay })
        assertNull(refreshed.testProgress)
        assertEquals(true, refreshed.testRetestFailed)
        assertSame(complete, complete.withResult(MemberDelay("late", 99)))

        val newRun = GroupTestProgress.start(listOf("a", "b")).withResult(MemberDelay("a", 68))
        assertEquals(NodeDelay.Measured(68), groups.withTests(mapOf("Proxy" to newRun)).single().nodes.first().delay)
    }

    @Test
    fun `cancelling restores unresolved rows and preserves returned results`() {
        val groups = listOf(group("Proxy", node("a"), node("b", NodeDelay.Measured(90))))
        val cancelled = GroupTestProgress.start(listOf("a", "b"))
            .withResult(MemberDelay("a", 70))
            .finish()

        val shown = groups.withTests(mapOf("Proxy" to cancelled)).single()
        assertEquals(listOf(NodeDelay.Measured(70), NodeDelay.Measured(90)), shown.nodes.map { it.delay })
        assertNull(shown.testProgress)
    }

    @Test
    fun `all successful results remain visible over a stale list after loading stops`() {
        val groups = listOf(group("Proxy", node("a", NodeDelay.Measured(999)), node("b", NodeDelay.Failed)))
        val complete = GroupTestProgress.start(listOf("a", "b"))
            .withResult(MemberDelay("b", 186))
            .withResult(MemberDelay("a", 73))
            .finish()

        val shown = groups.withTests(mapOf("Proxy" to complete)).single()
        assertEquals(listOf(NodeDelay.Measured(73), NodeDelay.Measured(186)), shown.nodes.map { it.delay })
        assertNull(shown.testProgress)
    }

    private fun GroupTestProgress.withResult(result: MemberDelay) = withEvent(GroupDelayEvent.Member(result))

    private fun failed(name: String, code: Int) =
        GroupDelayEvent.MemberFailed(name, MeowzAndroidApiException.Http("testProxyDelay", code))

    private fun history(delay: Int) = ProxyHistory(timeMillis = 0, delay = delay)

    private fun node(name: String, delay: NodeDelay = NodeDelay.Untested) =
        ProxyNodeUi(name = name, type = "Shadowsocks", delay = delay, selected = false)

    private fun group(name: String, vararg nodes: ProxyNodeUi) =
        ProxyGroupUi(name = name, type = "Selector", now = nodes.first().name, nodes = nodes.toList())
}
