package io.github.bryanheby.meowz.android.repo

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.rusttier.android.perapp.AtomicPerAppStore
import org.rusttier.android.perapp.PerAppMode
import org.rusttier.android.perapp.PerAppPolicy
import org.rusttier.android.perapp.PolicyRead

class LegacyRulesMigrationTest {
    @get:Rule val folder = TemporaryFolder()
    private val ce get() = folder.root.resolve("ce").apply { mkdirs() }
    private val de get() = folder.root.resolve("de").apply { mkdirs() }
    private val current get() = ce.resolve("per_app_routing.json")
    private val previous get() = ce.resolve("rusttier-app-rules.json")
    private val allow = PerAppPolicy(PerAppMode.Allow, setOf("old.allowed"))
    private val exclude = PerAppPolicy(PerAppMode.Exclude, setOf("old.excluded"))
    private val legacyAllow = """{"app_mode":"allow","packages":["old.allowed"]}"""
    private val legacyExclude = """{"app_mode":"exclude","packages":["old.excluded"],"network":"1234"}"""
    private fun zt(root: File) = root.resolve("zerotier").apply { mkdirs() }.resolve("settings.json")
    private fun store(unlocked: Boolean = true) = migrateLegacyRustTierRules(unlocked, { ce }, { de })

    @Test fun missingNeverInheritsTheProxyOrAnUnrelatedOverlaySetting() {
        ce.resolve("per_app").writeText("proxy\nproxy.allowed")
        zt(ce).writeText("""{"network":"1234"}""")
        assertEquals(PolicyRead.Missing, store().read())
        assertFalse(current.exists())
    }

    @Test fun explicitRtWinsAndMigrationDoesNotOverwriteEitherOlderSource() {
        previous.writeText(legacyAllow)
        zt(ce).writeText(legacyExclude)
        zt(de).writeText("invalid")
        assertEquals(allow, store().load())
        assertTrue(current.isFile)
        assertEquals(allow, AtomicPerAppStore(current).load())
        assertEquals(legacyAllow, previous.readText())
        assertEquals(legacyExclude, zt(ce).readText())
        store().save(PerAppPolicy())
        assertEquals(PerAppPolicy(), store().load())
        current.delete()
        assertThrows(IOException::class.java) { store() }
    }

    @Test fun missingPolicyWithAnOlderPublicationMarkerCannotReimportStaleRules() {
        ce.resolve("per_app_routing.json.lock").writeBytes(byteArrayOf(1))
        previous.writeText(legacyAllow)
        assertThrows(IOException::class.java) { store() }
        assertFalse(current.exists())
    }

    @Test fun corruptSdkFileRequiresAnExplicitResetAndNeverImportsLegacyRules() {
        previous.writeText(legacyAllow)
        current.writeText("invalid")
        assertEquals(PolicyRead.Corrupt, store().read())
        assertEquals("invalid", current.readText())
        store().resetCorruptPolicy()
        assertEquals(PolicyRead.Valid(PerAppPolicy()), store().read())
        assertEquals(legacyAllow, previous.readText())
    }

    @Test fun credentialSettingsBeatDirectBootAndUnsupportedEmptyListsNeverWidenToAll() {
        zt(de).writeText(legacyExclude)
        for (mode in listOf("allow", "exclude")) {
            val empty = """{"app_mode":"$mode","packages":[]}"""
            zt(ce).writeText(empty)
            assertThrows(IOException::class.java) { store() }
            assertEquals(empty, zt(ce).readText())
            assertFalse(current.exists())
        }
        zt(ce).writeText(legacyAllow)
        assertEquals(allow, store().load())
    }

    @Test fun lockedStorageCannotBeReplacedByAnOlderDeviceProtectedSelection() {
        zt(de).writeText(legacyExclude)
        assertThrows(IOException::class.java) { store(false) }
        assertFalse(current.exists())
        assertEquals(exclude, store().load())
        zt(de).writeText(legacyAllow)
        assertEquals(exclude, store().load())
    }

    @Test fun invalidHigherPrioritySourcesAndInterruptedMigrationCannotRelaxTheRules() {
        zt(ce).writeText("""{"app_mode":"all","packages":[]}""")
        for (text in listOf("{}", "bad", """{"app_mode":"exclude"}""", """{"app_mode":"allow","packages":[1]}""")) {
            previous.writeText(text)
            assertThrows(IOException::class.java) { store() }
            assertFalse(current.exists())
        }
        previous.writeText(legacyAllow)
        current.mkdir()
        assertEquals(PolicyRead.Unavailable, store().read())
        current.delete()
        ce.resolve("per_app_routing.json.tmp").writeText("{")
        assertEquals(allow, store().load())
        current.writeText("bad")
        assertEquals(PolicyRead.Corrupt, store().read())
        assertEquals("bad", current.readText())
    }

    @Test fun publicationFailureLeavesBothLegacyFilesIntactForRetry() {
        previous.writeText(legacyAllow)
        zt(ce).writeText(legacyExclude)
        val blocked = ce.resolve("rusttier-app-rules.migration").apply { mkdir() }
        assertThrows(IOException::class.java) { store() }
        assertFalse(current.exists())
        assertEquals(legacyAllow, previous.readText())
        assertEquals(legacyExclude, zt(ce).readText())
        assertTrue(blocked.delete())
        assertEquals(allow, store().load())
    }

    @Test fun malformedOrUnreadableCredentialSettingsBlockDeviceFallback() {
        zt(de).writeText("""{"app_mode":"all","packages":[]}""")
        val settings = zt(ce)
        settings.mkdir()
        assertThrows(IOException::class.java) { store() }
        assertTrue(settings.delete())
        settings.writeText("""{"app_mode":"allow"}""")
        assertThrows(IOException::class.java) { store() }
        assertFalse(current.exists())
    }

    @Test fun migrationAndExplicitSaveAreSerializedAcrossStoreInstances() {
        previous.writeText(legacyAllow)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val migration = pool.submit<PerAppPolicy> { start.await(); store().load() }
            val save = pool.submit { start.await(); store().save(exclude) }
            start.countDown()
            assertTrue(migration.get(5, TimeUnit.SECONDS) in setOf(allow, exclude))
            save.get(5, TimeUnit.SECONDS)
            assertEquals(exclude, store().load())
            assertEquals(legacyAllow, previous.readText())
        } finally {
            pool.shutdownNow()
        }
    }
}
