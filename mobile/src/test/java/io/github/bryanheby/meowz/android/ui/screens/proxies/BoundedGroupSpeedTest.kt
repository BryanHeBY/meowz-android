package io.github.bryanheby.meowz.android.ui.screens.proxies

import io.github.bryanheby.meowz.android.api.BoundedAdaptiveSpeedReceipt
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import io.github.bryanheby.meowz.android.aidl.ControllerEndpoint
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class BoundedGroupSpeedTest {
    private val plan = adaptiveProbePlan(listOf("alpha", "beta"), true, true)

    private suspend fun simulate(
        group: String,
        steps: List<AdaptiveProbeStep> = plan,
    ): List<AdaptiveProbeState> {
        val controller = URI(System.getenv("MEOWZ_BOUNDED_CONTROLLER"))
        check(controller.host == "127.0.0.1")
        val session = ControllerSession(1, "fixture-run", null, ControllerEndpoint(controller.port, "a".repeat(64)))
        val api = MeowzAndroidApi.SessionFactory().forSession(session)
        val endpoint = System.getenv("MEOWZ_BOUNDED_HTTPS")
        val events = linkedMapOf<AdaptiveProbeStep, AdaptiveProbeState>()
        runBoundedAdaptiveProbePlan(steps, { true }, { step, value -> events[step] = value }) { step, index ->
            val upload = step.direction == AdaptiveProbeDirection.Upload
            api.boundedAdaptiveSpeedTest(
                group, step.member, "$endpoint/$group/" + if (upload) "up" else "down?bytes=1048576",
                upload, false, "e56d8e24-5f5a-4b6e-b0c8-c92dfabc10f8", index, steps.size,
            )
        }
        return steps.map(events::getValue)
    }

    @Test fun rejectsOversizedPlanWithoutIssuingEvenTheFirstRequest() = runTest {
        val oversized = adaptiveProbePlan(listOf("alpha", "beta", "gamma"), true, true)
        val states = mutableListOf<AdaptiveProbeState>()
        runBoundedAdaptiveProbePlan(oversized, { true }, { _, state -> states += state }) { _, _ ->
            error("Plan must be rejected before requesting the controller")
        }
        assertEquals(List(6) { AdaptiveProbeState.OverBudget }, states)
    }

    @Test fun oldGenerationDoesNotPublishAReceiptOrLaunchAnotherStep() = runTest {
        var current = true
        val states = mutableListOf<AdaptiveProbeState>()
        var calls = 0
        runBoundedAdaptiveProbePlan(plan, { current }, { _, state -> states += state }) { step, _ ->
            calls++
            current = false
            BoundedAdaptiveSpeedReceipt(step.member, "download", 200, "complete", "old-run", 0, 1048576, 20.0, false)
        }
        assertEquals(1, calls)
        assertEquals(listOf(AdaptiveProbeState.Running), states)
    }

    @Test fun entirePlanHasOneDeadlineAndNeverResumesAfterCancellation() = runTest {
        val states = linkedMapOf<AdaptiveProbeStep, AdaptiveProbeState>()
        runBoundedAdaptiveProbePlan(plan, { true }, { step, state -> states[step] = state }) { _, _ ->
            kotlinx.coroutines.delay(60_001)
            error("Should have stopped waiting by the plan deadline")
        }
        assertTrue(states[plan.first()] is AdaptiveProbeState.Failed)
        assertEquals(List(3) { AdaptiveProbeState.Skipped }, plan.drop(1).map(states::getValue))
    }

    @Test fun controllerContractWithRealLoopbackHttps() = runBlocking {
        assumeTrue(System.getenv("MEOWZ_BOUNDED_CONTROLLER") != null)
        val complete = simulate("four").map { it as AdaptiveProbeState.Complete }
        assertEquals(listOf(200, 204, 200, 204), complete.map { it.httpStatus })
        assertEquals(4 * 1048576L, complete.sumOf { it.result.bytes })
        val rejected = simulate("reject")
        assertTrue(rejected.first() is AdaptiveProbeState.Failed)
        assertEquals(List(3) { AdaptiveProbeState.Skipped }, rejected.drop(1))
        assertEquals(AdaptiveProbeState.Incomplete(13337, 200), simulate("short").first())
        assertEquals(AdaptiveProbeState.Incomplete(0, 204), simulate("zero").first())
        for (group in listOf("oversize", "truncated", "tls", "redirect", "bad-ack", "bad-member", "bad-run", "no-retry", "legacy")) {
            val steps = if (group == "bad-ack") plan.filter { it.direction == AdaptiveProbeDirection.Upload } else plan
            val result = simulate(group, steps)
            if (group in setOf("legacy", "bad-ack", "bad-member", "bad-run")) {
                assertEquals(AdaptiveProbeState.Unconfirmed, result.first())
            } else {
                assertTrue(group, result.first() is AdaptiveProbeState.Failed)
            }
            assertEquals(List(steps.size - 1) { AdaptiveProbeState.Skipped }, result.drop(1))
        }
    }
}
