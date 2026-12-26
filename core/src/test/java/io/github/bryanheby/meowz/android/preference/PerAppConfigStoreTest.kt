package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppMode
import io.github.bryanheby.meowz.android.repo.PerAppRepository
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PerAppConfigStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun storeFile(): File = File(tmp.root, "per_app")

    @Test
    fun `nothing saved means legacy prefs still own the config`() {
        assertNull(PerAppConfigStore(storeFile()).load())
    }

    @Test
    fun `a save is visible to a separate instance`() {
        // Stands in for the UI process writing and `:vpn` reading.
        PerAppConfigStore(storeFile())
            .save("bypass", setOf("com.tencent.mm", "com.eg.android.AlipayGphone"))

        val stored = PerAppConfigStore(storeFile()).load()
        assertEquals("bypass", stored?.mode)
        assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone"), stored?.packages)
    }

    @Test
    fun `a later save replaces the earlier one`() {
        val store = PerAppConfigStore(storeFile())
        store.save("proxy", setOf("a.b.c"))
        store.save("bypass", setOf("x.y.z"))

        val stored = store.load()
        assertEquals("bypass", stored?.mode)
        assertEquals(setOf("x.y.z"), stored?.packages)
        assertFalse(File(tmp.root, "per_app.tmp").exists())
    }

    @Test
    fun `an empty file is corruption`() {
        storeFile().writeText("")
        assertThrows(IOException::class.java) { PerAppConfigStore(storeFile()).load() }
    }

    @Test
    fun `mode-only file round-trips with an empty package set`() {
        PerAppConfigStore(storeFile()).save("proxy", emptySet())

        val stored = PerAppConfigStore(storeFile()).load()
        assertEquals("proxy", stored?.mode)
        assertTrue(stored?.packages?.isEmpty() == true)
    }

    @Test
    fun `failed save preserves the last cross-process config`() {
        val file = storeFile()
        val store = PerAppConfigStore(file)
        store.save("bypass", setOf("a.b.c"))
        // A directory at the staging path forces a real write failure.
        File(file.path + ".tmp").mkdir()
        val repo = io.github.bryanheby.meowz.android.repo.PerAppRepository(store = store)
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            kotlinx.coroutines.runBlocking {
                repo.save(io.github.bryanheby.meowz.android.repo.PerAppConfig(
                    io.github.bryanheby.meowz.android.repo.PerAppMode.Proxy, setOf("x.y.z"),
                ))
            }
        }
        assertEquals(PerAppConfigStore.Stored("bypass", setOf("a.b.c")),
            PerAppConfigStore(file).load())
    }

    private fun reader(legacy: () -> Pair<String?, String?>) =
        PerAppRepository(store = PerAppConfigStore(storeFile()), legacy = legacy)

    @Test fun newInstallAndExplicitEmptyAreDistinctFromMissingAfterMigration() {
        val first = reader { null to null }
        assertEquals(PerAppConfig(), first.read())
        assertFalse(storeFile().exists())
        PerAppConfigStore(storeFile()).save("bypass", emptySet())
        val next = reader { error("must not use the downgrade mirror") }
        assertEquals(PerAppConfig(PerAppMode.Bypass), next.read())
        assertTrue(storeFile().delete())
        assertThrows(IOException::class.java) { next.read() }
    }

    @Test fun migrateOnceAndRejectUnreadableTruncatedOrReplacedAuthoritativeRules() {
        val reader = reader { "proxy" to """["qa.a"]""" }
        assertEquals(PerAppConfig(PerAppMode.Proxy, setOf("qa.a")), runBlocking { reader.load() })
        val saved = storeFile().readText()
        val other = reader { "bypass" to "[]" }
        assertEquals(reader.read(), other.read())
        for (bad in listOf("", "proxy", "other", "proxy\nbad/name", saved.dropLast(2), saved.replace("qa.a", "qa.b"))) {
            storeFile().writeText(bad)
            assertThrows(IOException::class.java) { other.read() }
            assertEquals(bad, storeFile().readText())
        }
        assertTrue(storeFile().delete())
        assertTrue(storeFile().mkdir())
        assertThrows(IOException::class.java) { other.read() }
    }

    @Test fun incompletePreferencesAndInterruptedMigrationNeverBecomeAll() {
        for (pair in listOf(null to "[]", "proxy" to null, "other" to "[]", "bypass" to "bad", "proxy" to "[1]")) {
            assertThrows(IOException::class.java) { reader { pair }.read() }
            assertFalse(storeFile().exists())
        }
        val blocker = File(storeFile().path + ".tmp")
        assertTrue(blocker.mkdir())
        val repo = reader { "bypass" to """["qa.a"]""" }
        assertThrows(IOException::class.java) { repo.read() }
        blocker.delete()
        assertEquals(PerAppConfig(PerAppMode.Bypass, setOf("qa.a")), repo.read())
    }

    @Test fun originalFileWinsOverOldPreferences() {
        storeFile().writeText("proxy\nqa.a")
        assertEquals(PerAppConfig(PerAppMode.Proxy, setOf("qa.a")), reader { "bypass" to "[]" }.read())
    }
}
