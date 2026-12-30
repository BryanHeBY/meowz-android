package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.perapp.PerAppMode
import org.rusttier.android.perapp.PerAppPolicy
import org.rusttier.android.perapp.PolicyRead
import org.rusttier.android.ui.PerAppRuntimeSummary

class MeowzRustTierPerAppHostTest {
    @Test fun independentAppRulesStayAvailableWithoutOrdinaryDirectCompanion() {
        assertFalse(hostedPerAppRulesSupported(32))
        assertTrue(hostedPerAppRulesSupported(33))
        assertTrue(hostedPerAppRulesSupported(37))
        assertEquals(PerAppMode.All, PerAppPolicy().mode)
    }

    private val policy = PerAppPolicy(PerAppMode.Allow, setOf("test.allowed"))
    private val installed = HostedVpnModeState(
        1, false, true, false, true, "Applied", null, null,
        rustTierAppPolicy = appPolicyFingerprint(policy.mode.key, policy.packages),
    )
    private val previous = PerAppRuntimeSummary(policy, enforced = true, appliedToCurrentSession = true)

    @Test fun anEarlierRefreshCannotOverwriteTheNextSaveOrItsCurrentSessionStatus() = runTest {
        val summaries = MeowzRustTierPerAppHost.Summaries(supported = true)
        val releaseRead = CompletableDeferred<Unit>()
        val refresh = async(start = CoroutineStart.UNDISPATCHED) {
            summaries.update { current ->
                val stale = MeowzRustTierPerAppHost.summaryAfterRead(current, PolicyRead.Missing, installed, null)
                releaseRead.await()
                stale
            }
        }
        val save = async(start = CoroutineStart.UNDISPATCHED) {
            summaries.update { current ->
                MeowzRustTierPerAppHost.summaryAfterRead(current, PolicyRead.Valid(policy), installed, null)
            }
        }
        assertFalse(save.isCompleted)
        releaseRead.complete(Unit)
        assertEquals(false, refresh.await().appliedToCurrentSession)
        assertEquals(save.await(), summaries.flow.value)
        assertEquals(policy, summaries.flow.value.policy)
        assertEquals(true, summaries.flow.value.appliedToCurrentSession)
    }

    @Test fun aCancelledWaiterDoesNotClearTheNextPublishedPolicy() = runTest {
        val summaries = MeowzRustTierPerAppHost.Summaries(supported = true)
        val releaseSave = CompletableDeferred<Unit>()
        val save = async(start = CoroutineStart.UNDISPATCHED) {
            summaries.update {
                releaseSave.await()
                previous
            }
        }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            summaries.update { error("A cancelled update cannot start a file operation") }
        }
        cancelled.cancelAndJoin()
        releaseSave.complete(Unit)
        save.await()
        assertEquals(previous, summaries.flow.value)
    }

    @Test fun onlyCorruptionOffersResetAndNeitherReadFailureClaimsLiveEnforcement() {
        for (read in listOf(PolicyRead.Corrupt, PolicyRead.Unavailable)) {
            val summary = MeowzRustTierPerAppHost.summaryAfterRead(previous, read, installed, "unreadable")
            assertEquals(policy, summary.policy)
            assertTrue(summary.loadFailed)
            assertEquals(read == PolicyRead.Corrupt, summary.canReset)
            assertFalse(summary.enforced)
            assertNull(summary.appliedToCurrentSession)
            assertEquals("unreadable", summary.lastError)
        }
    }

    @Test fun retryClearsErrorsAndChecksTheCurrentReaderBeforeShowingTheSavedPolicyAsApplied() {
        val failed = previous.copy(loadFailed = true, canReset = true, lastError = "corrupt")
        val recovered = MeowzRustTierPerAppHost.summaryAfterRead(failed, PolicyRead.Valid(policy), installed, null)
        assertFalse(recovered.loadFailed)
        assertFalse(recovered.canReset)
        assertNull(recovered.lastError)
        assertEquals(true, recovered.appliedToCurrentSession)
        val missing = MeowzRustTierPerAppHost.summaryAfterRead(recovered, PolicyRead.Missing, installed, null)
        assertEquals(PerAppPolicy(), missing.policy)
        assertEquals(false, missing.appliedToCurrentSession)
    }
}
