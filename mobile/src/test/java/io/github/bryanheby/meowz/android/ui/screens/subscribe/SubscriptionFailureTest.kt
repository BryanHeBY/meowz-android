package io.github.bryanheby.meowz.android.ui.screens.subscribe

import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.subscription.SubscriptionFailure
import io.github.bryanheby.meowz.android.subscription.SubscriptionStage
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SubscriptionFailureTest {
    @Test fun errorsNeverReuseArbitraryMessagesOrNestedExceptions() {
        val marker = "https://synthetic:secret@example.invalid/path?token=synthetic"
        val failure = IOException(marker, IOException(marker))
        assertFalse(failure.publicReason().contains("synthetic"))
        val invalid = SubscriptionFailure(SubscriptionStage.Validation)
        assertEquals(SubscriptionStage.Validation.hint, invalid.publicReason())
        assertThrows(CancellationException::class.java) { CancellationException().publicReason() }
    }

    @Test fun exportRejectsMissingEmptyAndUnreadableProfilesAndCanRetry() = runTest {
        assertNull(exportableYaml { null })
        assertNull(exportableYaml { ProfileRecord() })
        assertNull(exportableYaml { throw IOException() })
        assertEquals("proxies: []", exportableYaml { ProfileRecord(yamlContent = "proxies: []") })
        try {
            exportableYaml { throw CancellationException() }
            fail("cancellation swallowed")
        } catch (_: CancellationException) {
            // The caller owns cancellation.
        }
    }
}
