package org.rusttier.android.perapp

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicPerAppStoreTest {
    @Test
    fun savesAndLoadsAtomicallyWithoutLeavingTempFile() {
        val dir = Files.createTempDirectory("rt-perapp-store").toFile()
        try {
            val file = dir.resolve("per_app_routing.json")
            val store = AtomicPerAppStore(file)
            assertEquals(AtomicPerAppStore.LoadResult.Missing, store.loadResult())
            assertEquals(PerAppPolicy(), store.load())

            val policy = PerAppPolicy(
                mode = PerAppMode.Exclude,
                packages = setOf("com.example.two", "com.example.one"),
                includeRoot = false,
                allUsers = true,
            )
            store.save(policy)
            assertTrue(file.isFile)
            assertFalse(dir.resolve("per_app_routing.json.tmp").exists())
            assertEquals(AtomicPerAppStore.LoadResult.Valid(policy.normalized()), store.loadResult())
            assertEquals(policy.normalized(), store.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun acceptsExplicitAllAndLegacyJsonWithoutOptionalFlags() {
        val dir = Files.createTempDirectory("rt-perapp-legacy").toFile()
        try {
            val file = dir.resolve("per_app_routing.json")
            val store = AtomicPerAppStore(file)

            file.writeText("""{"mode":"all"}""", Charsets.UTF_8)
            assertEquals(PerAppPolicy(mode = PerAppMode.All), store.load())

            file.writeText("""{"mode":"allow","packages":["com.example.a"]}""", Charsets.UTF_8)
            assertEquals(
                PerAppPolicy(mode = PerAppMode.Allow, packages = setOf("com.example.a"), includeRoot = false, allUsers = true),
                store.load(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsTruncatedUnknownModeInvalidPackageAndEmptyFileInsteadOfFallingBackToAll() {
        val dir = Files.createTempDirectory("rt-perapp-corrupt").toFile()
        try {
            val file = dir.resolve("per_app_routing.json")
            val store = AtomicPerAppStore(file)

            val corruptPayloads = listOf(
                """{"mode":"exclude"}""",
                """{"mode":"exclude","packages":null}""",
                """{"mode":"allow"}""",
                """{"mode":"allow","packages":null}""",
                "",
                "   ",
                """{"mode":"allow","packages":["com.example""",
                """{"mode":"mystery","packages":["com.example.a"]}""",
                """{"packages":["com.example.a"]}""",
                """{"mode":"allow","packages":["bad/package"]}""",
                """{"mode":"allow","packages":[123]}""",
                """{"mode":"allow","packages":"com.example.a"}""",
            )
            for (payload in corruptPayloads) {
                file.writeText(payload, Charsets.UTF_8)
                val res = store.loadResult()
                assertTrue("Expected Corrupt for payload=$payload, got $res", res is AtomicPerAppStore.LoadResult.Corrupt)
                val err = runCatching { store.load() }.exceptionOrNull()
                assertTrue("Expected PerAppPolicyException for payload=$payload, got $err", err is PerAppPolicyException)
            }

            // Recovery after overwriting with a valid policy.
            store.save(PerAppPolicy(mode = PerAppMode.Allow, packages = setOf("com.example.good")))
            assertEquals(
                PerAppPolicy(mode = PerAppMode.Allow, packages = setOf("com.example.good")),
                store.load(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun directoryAtStorePathReportsUnreadableAndThrows() {
        val dir = Files.createTempDirectory("rt-perapp-dir").toFile()
        try {
            val store = AtomicPerAppStore(dir)
            assertTrue(store.loadResult() is AtomicPerAppStore.LoadResult.Unreadable)
            assertTrue(runCatching { store.load() }.exceptionOrNull() is PerAppPolicyException)
        } finally {
            dir.deleteRecursively()
        }
    }
}
