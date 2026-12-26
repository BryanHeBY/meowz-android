package io.github.bryanheby.meowz.android.ui.screens.yaml

import io.github.bryanheby.meowz.android.contract.ProfileRecord
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class YamlEditorViewModelTest {
    private val original = ProfileRecord(id = 1, yamlContent = "base", yamlBackup = "old", revision = 1)
    private var stored: ProfileRecord? = original
    private var readFails = false
    private var validationFails = false
    private var invalid = false
    private var saves = 0
    private val restoring = CompletableDeferred<Unit>()

    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun editor() = YamlEditorViewModel(
        load = { if (readFails) throw IOException() else stored },
        validate = {
            if (validationFails) throw IOException()
            if (invalid) "invalid" else null
        },
        write = { expected, text ->
            saves++
            if (expected != stored || expected.url.isNotEmpty()) throw IOException()
            expected.copy(yamlContent = text, revision = expected.revision + 1).also { stored = it }
        },
        restore = {
            restoring.await()
            it.copy(yamlContent = it.yamlBackup, revision = it.revision + 1).also { result -> stored = result }
        },
        copyProfile = { null },
    )

    @Test fun unreadableMissingAndReadOnlyProfilesCannotSave() = runTest {
        readFails = true
        val editor = editor()
        runCurrent()
        assertNull(editor.document.value)
        assertNotNull(editor.error.value)
        editor.save { fail() }
        readFails = false
        stored = null
        editor.retryLoad()
        runCurrent()
        assertNull(editor.document.value)
        editor.save { fail() }
        stored = original.copy(url = "https://example.invalid")
        editor.retryLoad()
        runCurrent()
        assertTrue(editor.readOnly.value)
        editor.onEdit("forbidden")
        editor.save { fail() }
        runCurrent()
        assertEquals(0, saves)
    }

    @Test fun deletedOrReplacedRowKeepsDraftAndDirtyFlag() = runTest {
        val editor = editor()
        runCurrent()
        editor.onEdit("draft")
        for (replacement in listOf(null, original.copy(revision = 3))) {
            stored = replacement
            editor.save { fail() }
            runCurrent()
            assertTrue(editor.dirty.value)
            assertEquals("draft", editor.document.value!!.text)
            assertNotNull(editor.error.value)
        }
    }

    @Test fun validationSurvivesIoAndSaveChecksAgain() = runTest {
        val editor = editor()
        runCurrent()
        validationFails = true
        editor.onEdit("first")
        advanceTimeBy(301)
        assertNotNull(editor.error.value)
        validationFails = false
        editor.onEdit("second")
        advanceTimeBy(301)
        assertNull(editor.error.value)
        invalid = true
        editor.save { fail() }
        runCurrent()
        assertEquals(0, saves)
        invalid = false
        editor.save {}
        runCurrent()
        assertFalse(editor.dirty.value)
        assertEquals("second", stored!!.yamlContent)
        val reopened = editor()
        runCurrent()
        assertEquals("second", reopened.document.value!!.text)
    }

    @Test fun delayedRevertUpdatesBaselineWithoutReplacingNewerInput() = runTest {
        val editor = editor()
        runCurrent()
        editor.revert { fail() }
        runCurrent()
        val document = editor.document.value!!
        editor.onEdit("typed while waiting")
        restoring.complete(Unit)
        runCurrent()
        assertSame(document, editor.document.value)
        assertEquals("typed while waiting", document.text)
        assertTrue(editor.dirty.value)
        editor.save {}
        runCurrent()
        assertEquals(document.text, stored!!.yamlContent)
        assertFalse(editor.dirty.value)
    }
}
