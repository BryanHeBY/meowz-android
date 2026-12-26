package org.rusttier.android.perapp

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
    private fun store(unlocked: Boolean = true) = AtomicPerAppStore.withLegacy({ ce }, { de }, { unlocked })

    @Test fun missingNeverInheritsTheProxyOrAnUnrelatedOverlaySetting() {
        ce.resolve("per_app").writeText("proxy\nproxy.allowed")
        zt(ce).writeText("""{"network":"1234"}""")
        assertEquals(AtomicPerAppStore.LoadResult.Missing, store().loadResult())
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
        assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Unreadable)
    }

    @Test fun credentialSettingsBeatDirectBootAndEmptyAllowStaysEmpty() {
        zt(de).writeText(legacyExclude)
        zt(ce).writeText("""{"app_mode":"allow","packages":[]}""")
        assertEquals(PerAppPolicy(PerAppMode.Allow), store().load())
        assertEquals(PerAppPolicy(PerAppMode.Allow), store().load())
    }

    @Test fun lockedStorageCannotBeReplacedByAnOlderDeviceProtectedSelection() {
        zt(de).writeText(legacyExclude)
        assertTrue(store(false).loadResult() is AtomicPerAppStore.LoadResult.Unreadable)
        assertFalse(current.exists())
        assertEquals(exclude, store().load())
        zt(de).writeText(legacyAllow)
        assertEquals(exclude, store().load())
    }

    @Test fun invalidHigherPrioritySourcesAndInterruptedMigrationCannotRelaxTheRules() {
        zt(ce).writeText("""{"app_mode":"all","packages":[]}""")
        for (text in listOf("{}", "bad", """{"app_mode":"exclude"}""", """{"app_mode":"allow","packages":[1]}""")) {
            previous.writeText(text)
            assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Corrupt)
            assertFalse(current.exists())
        }
        previous.writeText(legacyAllow)
        current.mkdir()
        assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Unreadable)
        current.delete()
        ce.resolve("per_app_routing.json.tmp").writeText("{")
        assertEquals(allow, store().load())
        current.writeText("bad")
        assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Corrupt)
    }

    @Test fun publicationFailureLeavesBothLegacyFilesIntactForRetry() {
        previous.writeText(legacyAllow)
        zt(ce).writeText(legacyExclude)
        val blocked = ce.resolve("per_app_routing.json.tmp").apply { mkdir() }
        assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Unreadable)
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
        assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Unreadable)
        assertTrue(settings.delete())
        settings.writeText("""{"app_mode":"allow"}""")
        assertTrue(store().loadResult() is AtomicPerAppStore.LoadResult.Corrupt)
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
