package io.github.bryanheby.meowz.android.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProfileDatabaseNameTest {
    @get:Rule val work = TemporaryFolder()

    @Test fun unmigratedDatabaseKeepsItsWalUnderTheOriginalName() {
        val legacy = work.newFile("mihomo.db")
        val wal = work.newFile("mihomo.db-wal")
        val current = File(work.root, "meow.db")
        assertEquals(legacy.name, profileDatabaseName(legacy, current))
        assertTrue(legacy.exists())
        assertTrue(wal.exists())
        assertEquals(legacy.name, profileDatabaseName(legacy, current))
    }

    @Test fun prefersAnExistingCurrentDatabase() {
        val legacy = work.newFile("mihomo.db")
        val current = work.newFile("meow.db")
        assertEquals(current.name, profileDatabaseName(legacy, current))
    }
}
