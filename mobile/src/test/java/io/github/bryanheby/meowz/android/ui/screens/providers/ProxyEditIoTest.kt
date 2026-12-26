package io.github.bryanheby.meowz.android.ui.screens.providers

import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.ui.nav.Dest
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProxyEditIoTest {
    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun readAndWriteFailuresRemainRetryableAndUseTheLoadedRevision() = runTest {
        val original = ProfileRecord(
            id = 9, revision = 4,
            yamlContent = "proxies:\n  - { name: Local, type: snell, server: example.invalid, port: 443, psk: test }",
        )
        var failed = true
        var saved = false
        val editor = ProxyEditViewModel(
            route = Dest.ProxyEdit(9, "Local"),
            load = { if (failed) throw IOException() else original },
            validate = { null },
            write = { profile, text ->
                assertEquals(original, profile)
                if (failed) throw IOException()
                assertTrue("new.invalid" in text)
                profile.copy(yamlContent = text, revision = 5)
            },
        )
        runCurrent()
        assertFalse(editor.uiState.value.loading)
        assertNotNull(editor.uiState.value.error)
        failed = false
        editor.retryLoad()
        runCurrent()
        editor.update("server", "new.invalid")
        failed = true
        editor.save { fail() }
        runCurrent()
        assertTrue(editor.uiState.value.dirty)
        assertFalse(editor.uiState.value.saving)
        assertNotNull(editor.uiState.value.error)
        failed = false
        editor.save { saved = true }
        runCurrent()
        assertTrue(saved)
        assertFalse(editor.uiState.value.dirty)
    }
}
