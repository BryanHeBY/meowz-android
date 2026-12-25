package io.github.bryanheby.meowz.android.ui.screens.proxies

import io.github.bryanheby.meowz.android.api.AdaptiveMember
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedFailure
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedResult
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveParityTest {
    private fun shares(name: String, tcp: Double, udp: Double) =
        adaptiveShares(AdaptiveMember(name, tcp, udp, true, true), true)

    @Test fun normalizesByFullGroupUsingCurrentNinetyTenShares() {
        val members = linkedMapOf("tcp" to shares("tcp", .6, .1), "udp" to shares("udp", .4, .9))
        val tint = groupTint(members)
        assertEquals(1f, tint.getValue("tcp"), 0f)
        assertEquals(.45f / .55f, tint.getValue("udp"), .0001f)
        assertEquals(SchedulingShare.Reported(.4f), members.getValue("udp").tcp)
        assertEquals(1f, groupTint(mapOf("udp" to members.getValue("udp"))).getValue("udp"), 0f)
    }

    @Test fun fullControllerSnapshotSetsTintEvenWhenHighestMemberIsNotRendered() {
        val snapshot = listOf(
            AdaptiveMember("not rendered", 0.6, 0.1, true, true),
            AdaptiveMember("visible", 0.4, 0.9, true, true),
        )
        val visibleTints = adaptiveGroupTint(snapshot).filterKeys { it == "visible" }
        assertEquals(0.45f / 0.55f, visibleTints.getValue("visible"), 0.0001f)
    }

    @Test fun unknownUnsupportedUnavailableAndKnownZeroRemainDifferent() {
        val zero = shares("zero", 0.0, 0.0)
        assertEquals(SchedulingShare.Reported(0f), zero.udp)
        assertEquals(0f, groupTint(mapOf("zero" to zero)).getValue("zero"), 0f)
        assertEquals(SchedulingShare.Unknown, adaptiveShares(null, null).udp)
        assertEquals(SchedulingShare.Unsupported, adaptiveShares(null, false).udp)
        val cooled = adaptiveShares(AdaptiveMember("cooldown", 0.0, 0.0, false, false), true)
        assertEquals(SchedulingShare.Unavailable(confirmedZero = true), cooled.udp)
        assertTrue(groupTint(mapOf("unknown" to adaptiveShares(null, null))).isEmpty())
    }

    @Test fun sortingUsesOnlyChosenProtocolAndKeepsSourceOrderForTies() {
        val nodes = listOf("unknown", "a", "b", "c", "zero").map {
            ProxyNodeUi(it, "", NodeDelay.Untested, false)
        }
        val shares = mapOf("a" to shares("a", .6, .1), "b" to shares("b", .2, .8),
            "c" to shares("c", .2, .1), "zero" to shares("zero", 0.0, 0.0))
        assertEquals(nodes, nodes.orderedByShare(AdaptiveShareSort.Source, shares))
        assertEquals(listOf("a", "b", "c", "zero", "unknown"),
            nodes.orderedByShare(AdaptiveShareSort.Tcp, shares).map { it.name })
        assertEquals(listOf("b", "a", "c", "zero", "unknown"),
            nodes.orderedByShare(AdaptiveShareSort.Udp, shares).map { it.name })
    }

    @Test fun batchUsesOneCloudflareSiteAndTestsBothDirectionsInOrder() = runTest {
        val plan = adaptiveProbePlan(listOf("a", "b", "a"), download = true, upload = true)
        val events = linkedMapOf<AdaptiveProbeStep, AdaptiveProbeState>()
        val called = mutableListOf<AdaptiveProbeStep>()
        val done = runAdaptiveProbePlan(plan, { true }, { step, state -> events[step] = state }) { step ->
            called += step
            if (step == plan[1]) throw MeowzAndroidApiException.Http("probe", 502, "speed test upload timed out")
            AdaptiveSpeedResult(12.0, true, 1048576)
        }
        assertTrue(done)
        assertEquals(plan, called)
        assertEquals(listOf("a", "a", "b", "b"), plan.map { it.member })
        assertEquals(listOf(
            "https://speed.cloudflare.com/__down?bytes=1048576",
            "https://speed.cloudflare.com/__up",
        ), plan.map { it.direction.url }.distinct())
        assertEquals(AdaptiveProbeState.Failed(AdaptiveSpeedFailure.UploadTimeout), events[plan[1]])
        assertTrue(events[plan[0]] is AdaptiveProbeState.Complete)
        assertTrue(events[plan[3]] is AdaptiveProbeState.Complete)
        assertTrue(adaptiveProbePlan(listOf("a"), false, false).isEmpty())
    }

    @Test fun cancellationPreservesCompletedStepAndDoesNotStartNextMember() = runTest {
        val plan = adaptiveProbePlan(listOf("a", "b"), true, true)
        var current = true
        var calls = 0
        val events = plan.associateWith<_, AdaptiveProbeState> { AdaptiveProbeState.Waiting }.toMutableMap()
        assertFalse(runAdaptiveProbePlan(plan, { current }, { step, state -> events[step] = state }) {
            if (++calls == 2) current = false
            AdaptiveSpeedResult(12.0, true, 1048576)
        })
        val stopped = events.finishPending(AdaptiveProbeState.Cancelled)
        assertEquals(2, calls)
        assertTrue(stopped[plan[0]] is AdaptiveProbeState.Complete)
        assertEquals(AdaptiveProbeState.Cancelled, stopped[plan[3]])
    }

    @Test fun competingControllerTestStopsWithoutIssuingRemainingSteps() = runTest {
        val plan = adaptiveProbePlan(listOf("a", "b"), true, true)
        val events = linkedMapOf<AdaptiveProbeStep, AdaptiveProbeState>()
        var calls = 0
        assertFalse(runAdaptiveProbePlan(plan, { true }, { step, state -> events[step] = state }) {
            ++calls
            throw MeowzAndroidApiException.Http("probe", 409, "another speed test is active")
        })
        assertEquals(1, calls)
        assertEquals(AdaptiveProbeState.Busy, events[plan.first()])
    }

    @Test fun threeNodeSixStepPlanRunsAllStepsAcrossFailuresAndStopsOnCancel() = runTest {
        val plan = adaptiveProbePlan(listOf("n1", "n2", "n3"), download = true, upload = true)
        assertEquals(6, plan.size)
        val events = linkedMapOf<AdaptiveProbeStep, AdaptiveProbeState>()
        val called = mutableListOf<AdaptiveProbeStep>()
        val completed = runAdaptiveProbePlan(plan, { true }, { step, state -> events[step] = state }) { step ->
            called += step
            if (step == plan[0] || step == plan[1]) {
                throw MeowzAndroidApiException.Http("probe", 502, "speed test upload timed out")
            }
            AdaptiveSpeedResult(10.0, true, 1048576)
        }
        assertTrue(completed)
        assertEquals(plan, called)
        assertEquals(AdaptiveProbeState.Failed(AdaptiveSpeedFailure.UploadTimeout), events[plan[0]])
        assertEquals(AdaptiveProbeState.Failed(AdaptiveSpeedFailure.UploadTimeout), events[plan[1]])
        assertTrue(plan.drop(2).all { events[it] is AdaptiveProbeState.Complete })

        val cancelEvents = linkedMapOf<AdaptiveProbeStep, AdaptiveProbeState>()
        val cancelCalled = mutableListOf<AdaptiveProbeStep>()
        val cancelledDone = runAdaptiveProbePlan(plan, { true }, { step, state -> cancelEvents[step] = state }) { step ->
            cancelCalled += step
            if (step == plan[2]) throw MeowzAndroidApiException.Http("probe", 409, "speed test cancelled")
            AdaptiveSpeedResult(10.0, true, 1048576)
        }
        assertFalse(cancelledDone)
        assertEquals(plan.take(3), cancelCalled)
        assertEquals(AdaptiveProbeState.Cancelled, cancelEvents[plan[2]])
    }
}
