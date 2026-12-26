package io.github.bryanheby.meowz.android.repo

import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.subscription.SubscriptionUserInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileDownloadStateTest {
    private val before = ClashProfile(
        id = 2, url = "https://example.invalid/config", yamlContent = "A",
        yamlBackup = "A", lastUpdated = 12, selected = true,
    )

    @Test fun acceptsOnlyTheSameProviderSnapshot() {
        assertTrue(before.copy().sameDownloadState(before))
        assertFalse(before.copy(revision = before.revision + 1).sameDownloadState(before))
        assertFalse(before.copy(lastUpdated = 13).sameDownloadState(before))
        assertFalse(before.copy(yamlContent = "B", yamlBackup = "B").sameDownloadState(before))
        assertFalse(before.copy(yamlBackup = "last good B").sameDownloadState(before))
        assertFalse(before.copy(url = "https://example.invalid/else").sameDownloadState(before))
        assertFalse(before.copy(id = 3).sameDownloadState(before))
        assertFalse((null as ClashProfile?).sameDownloadState(before))
    }

    @Test fun currentQuotaBlocksAnOlderResponseEvenWithAnIdenticalBodyAndTime() {
        val next = before.copy(userInfo = SubscriptionUserInfo(upload = 1))
        assertFalse(next.sameDownloadState(before))
    }

    @Test fun applicationCountersAndSelectionAreNeverComparedForProviderWrites() {
        assertTrue(before.copy(tx = 10, rx = 4, selected = false, selectedProxy = "B").sameDownloadState(before))
    }
}
