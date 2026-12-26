package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.rusttier.android.ui.Profile

class HostedProfileRemovalTest {
    private val confirmed = Profile("a123456789abcdef", "Home", revision = "first")

    @Test fun staleConfirmationCannotStopNewSelection() = runTest {
        for (profile in listOf(confirmed.copy(revision = null), confirmed.copy(revision = "old"))) {
            assertFalse(removeConfirmedProfile(profile, { confirmed }, { error("stop") }, { error("remove") }))
        }
    }

    @Test fun identicalNetworkReAddedWhileBinderIsSuspendedSurvives() = runTest {
        var current = confirmed
        val started = CompletableDeferred<Unit>()
        val acknowledged = CompletableDeferred<Boolean>()
        val result = async {
            removeConfirmedProfile(confirmed, { current }, {
                started.complete(Unit)
                acknowledged.await()
            }, { error("must not delete a newer revision") })
        }
        started.await()
        current = confirmed.copy(revision = "second")
        acknowledged.complete(true)
        assertFalse(result.await())
    }

    @Test fun bothRetirementAndSdkConditionalRemovalMustSucceed() = runTest {
        assertFalse(removeConfirmedProfile(confirmed, { confirmed }, { false }, { error("remove") }))
        for (commit in listOf(false, true)) {
            assertEquals(commit, removeConfirmedProfile(confirmed, { confirmed }, { true }) {
                assertSame(confirmed, it)
                commit
            })
        }
    }
}
