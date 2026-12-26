package io.github.bryanheby.meowz.android.database

import androidx.room.Room
import io.github.bryanheby.meowz.android.contract.ProfileActivation
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests for the YAML editor's persistence layer: [ProfileDao.updateYamlContent]
 * (called when the user saves an edited config) and [ProfileDao.revertYamlContent]
 * (called when the user taps Revert — must restore the last upstream-fetched
 * yaml stored in [ClashProfile.yamlBackup]).
 */
@RunWith(AndroidJUnit4::class)
class ProfileDaoYamlTest {

    private lateinit var db: PrivateDatabase
    private lateinit var dao: ProfileDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PrivateDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.profileDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun updateYamlContent_changesContent_keepsBackup() {
        // A local profile (file import or copy): no URL.
        val id = dao.insert(
            ClashProfile(
                name = "test",
                yamlContent = "imported: true\n",
                yamlBackup = "imported: true\n",
            )
        )

        dao.updateYamlContent(id, "edited: true\n", 1)

        val after = dao.getById(id)!!
        assertEquals("edited: true\n", after.yamlContent)
        // Backup must NOT change on edit — it is what Revert restores.
        assertEquals("imported: true\n", after.yamlBackup)
    }

    @Test
    fun updateYamlContent_refusesSubscriptions() {
        val id = dao.insert(
            ClashProfile(
                name = "test",
                url = "https://example.com/c.yaml",
                yamlContent = "fetched: true\n",
                yamlBackup = "fetched: true\n",
            )
        )

        dao.updateYamlContent(id, "edited: true\n", 1)

        // The provider's config is read-only; the user edits a copy.
        assertEquals("fetched: true\n", dao.getById(id)!!.yamlContent)
    }

    @Test
    fun revertYamlContent_restoresBackupIntoContent() {
        val id = dao.insert(
            ClashProfile(
                name = "test",
                yamlContent = "edited: true\n",
                yamlBackup = "pristine: true\n",
            )
        )

        dao.revertYamlContent(id, 1)

        val after = dao.getById(id)!!
        assertEquals("pristine: true\n", after.yamlContent)
        // Backup remains the upstream snapshot — revert is idempotent.
        assertEquals("pristine: true\n", after.yamlBackup)
    }

    @Test
    fun revertYamlContent_isIdempotentWhenAlreadyPristine() {
        val id = dao.insert(
            ClashProfile(
                name = "test",
                yamlContent = "same: true\n",
                yamlBackup = "same: true\n",
            )
        )

        dao.revertYamlContent(id, 1)

        val after = dao.getById(id)!!
        assertEquals("same: true\n", after.yamlContent)
        assertEquals("same: true\n", after.yamlBackup)
    }

    @Test
    fun updateYamlContent_doesNotTouchOtherProfiles() {
        val id1 = dao.insert(ClashProfile(name = "a", yamlContent = "x: 1\n", yamlBackup = "x: 1\n"))
        val id2 = dao.insert(ClashProfile(name = "b", yamlContent = "y: 2\n", yamlBackup = "y: 2\n"))

        dao.updateYamlContent(id1, "x: 99\n", 1)

        assertEquals("x: 99\n", dao.getById(id1)!!.yamlContent)
        assertEquals("y: 2\n", dao.getById(id2)!!.yamlContent)
        assertEquals("y: 2\n", dao.getById(id2)!!.yamlBackup)
    }

    @Test
    fun writesRequireAnExistingEditableRevisionAndRevertsRequireItsBackup() {
        val id = dao.insert(ClashProfile(yamlContent = "original", yamlBackup = "backup"))
        val loaded = dao.getById(id)!!
        assertEquals(1, dao.updateYamlContent(id, "parallel", loaded.revision))
        assertEquals(0, dao.updateYamlContent(id, "stale", loaded.revision))
        assertEquals(0, dao.revertYamlContent(id, loaded.revision))
        val newer = dao.getById(id)!!
        assertEquals("parallel", newer.yamlContent)
        assertEquals(1, dao.revertYamlContent(id, newer.revision))
        assertEquals("backup", dao.getById(id)!!.yamlContent)
        dao.delete(newer)
        assertEquals(0, dao.updateYamlContent(id, "lost", newer.revision + 1))
        assertEquals(0, dao.revertYamlContent(id, newer.revision + 1))
        val missingBackup = dao.insert(ClashProfile(yamlContent = "keep"))
        assertEquals(0, dao.revertYamlContent(missingBackup, 1))
        val sub = dao.insert(ClashProfile(url = "https://example.invalid", yamlContent = "old", yamlBackup = "new"))
        assertEquals(0, dao.updateYamlContent(sub, "forbidden", 1))
        assertEquals(1, dao.revertYamlContent(sub, 1))
    }

    @Test
    fun refreshingWhileDisconnectedKeepsTheLastAppliedBodyAndCurrentSource() {
        val before = ClashProfile(
            name = "A", url = "https://a.invalid/config", selected = true,
            yamlContent = "proxies: [accepted]", yamlBackup = "proxies: [accepted]",
        )
        val id = dao.insert(before)
        assertEquals(1, dao.recordAppliedYaml(id, before.yamlContent))
        assertEquals(ProfileActivation.Applied, dao.getSelected()!!.activation)
        dao.updateSource(id, "B", "https://b.invalid/config")
        dao.storeFetched(before.copy(id = id))
        assertEquals(ProfileActivation.Applied, dao.getSelected()!!.activation)
        val refused = "proxies: [refused]"
        assertEquals(1, dao.storeFetched(before.copy(id = id, yamlContent = refused)))
        assertEquals(before.yamlContent, dao.getById(id)!!.appliedYaml)

        assertEquals(0, dao.restoreAppliedYaml(id, before.url, refused, before.yamlContent, dao.getSelected()!!.revision))
        assertEquals(0, dao.restoreAppliedYaml(id, "https://b.invalid/config", "stale", before.yamlContent, dao.getSelected()!!.revision))
        val downloaded = dao.getSelected()!!
        assertEquals(ProfileActivation.Downloaded, downloaded.activation)
        assertEquals(0, dao.markChecked(id, downloaded.revision - 1, ProfileActivation.Validated))
        assertEquals(1, dao.markChecked(id, downloaded.revision, ProfileActivation.Validated))
        assertEquals(1, dao.restoreAppliedYaml(
            id, downloaded.url, refused, before.yamlContent, downloaded.revision, ProfileActivation.RestoredAfterStartFailure,
        ))
        assertEquals(1, dao.recordAppliedYaml(id, before.yamlContent))

        val restored = dao.getById(id)!!
        assertEquals(ProfileActivation.RestoredAfterStartFailure, restored.activation)
        assertEquals(downloaded.revision, restored.rejectedRevision)
        assertEquals(restored.revision, restored.appliedRevision)
        assertEquals("B", restored.name)
        assertEquals("https://b.invalid/config", restored.url)
        assertEquals(before.yamlContent, restored.yamlContent)
    }
}
