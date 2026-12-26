package io.github.bryanheby.meowz.android.database

import android.database.sqlite.SQLiteBlobTooBigException
import androidx.room.*
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import io.github.bryanheby.meowz.android.contract.ProfileActivation
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.subscription.AutoUpdateSchedule
import io.github.bryanheby.meowz.android.subscription.SubscriptionUserInfo
import kotlinx.coroutines.flow.Flow

fun ClashProfile.toRecord(): ProfileRecord = ProfileRecord(
    id = id,
    name = name,
    url = url,
    yamlContent = yamlContent,
    selected = selected,
    lastUpdated = lastUpdated,
    tx = tx,
    rx = rx,
    selectedProxy = selectedProxy,
    yamlBackup = yamlBackup,
    userInfo = userInfo,
    autoUpdate = autoUpdate,
    updateIntervalHours = updateIntervalHours,
    appliedYaml = appliedYaml,
    revision = revision,
    activation = activation,
    appliedRevision = appliedRevision,
    rejectedRevision = rejectedRevision,
)

@Entity(tableName = "clash_profile")
data class ClashProfile(
    @PrimaryKey(autoGenerate = true) var id: Long = 0,
    var name: String = "",
    var url: String = "",
    @ColumnInfo(name = "yaml_content") var yamlContent: String = "",
    var selected: Boolean = false,
    @ColumnInfo(name = "last_updated") var lastUpdated: Long = 0,
    var tx: Long = 0,
    var rx: Long = 0,
    @ColumnInfo(name = "selected_proxy") var selectedProxy: String = "",
    @ColumnInfo(name = "yaml_backup") var yamlBackup: String = "",
    /** Provider-reported plan usage as of the last successful fetch; see [SubscriptionUserInfo]. */
    @Embedded(prefix = "sub_") var userInfo: SubscriptionUserInfo = SubscriptionUserInfo.NONE,
    // Background refresh schedule, see AutoUpdateSchedule. File imports carry
    // the defaults too but are never refreshed: they have no URL.
    @ColumnInfo(name = "auto_update", defaultValue = "1") var autoUpdate: Boolean = true,
    @ColumnInfo(name = "update_interval_hours", defaultValue = "24")
    var updateIntervalHours: Int = AutoUpdateSchedule.DEFAULT_INTERVAL_HOURS,
    @ColumnInfo(name = "applied_yaml", defaultValue = "''") val appliedYaml: String = "",
    @ColumnInfo(defaultValue = "1") val revision: Long = 1,
    @ColumnInfo(defaultValue = "'Unknown'") val activation: ProfileActivation = ProfileActivation.Unknown,
    @ColumnInfo(name = "applied_revision", defaultValue = "0") val appliedRevision: Long = 0,
    @ColumnInfo(name = "rejected_revision", defaultValue = "0") val rejectedRevision: Long = 0,
)

@Dao
interface ProfileDao {
    @Query("SELECT * FROM clash_profile ORDER BY id ASC")
    fun allRows(): List<ClashProfile>

    @Query("SELECT * FROM clash_profile WHERE selected = 1 LIMIT 1")
    fun selectedRow(): ClashProfile?

    // Changing the source without changing the bytes does not invalidate an installation.
    @Query("UPDATE clash_profile SET applied_yaml = :yaml, applied_revision = revision, " +
        "activation = CASE WHEN activation IN ('RestoredAfterRejection', 'RestoredAfterStartFailure') " +
        "THEN activation ELSE 'Applied' END WHERE id = :id AND selected = 1 AND url <> '' AND yaml_content = :yaml")
    fun recordAppliedYaml(id: Long, yaml: String): Int

    // Late UI-process validation cannot downgrade a result already published by the VPN process.
    @Query("UPDATE clash_profile SET activation = :result, " +
        "rejected_revision = CASE WHEN :result = 'ValidationRejected' THEN revision ELSE 0 END " +
        "WHERE id = :id AND selected = 1 AND revision = :revision AND url <> '' AND activation = 'Downloaded'")
    fun markChecked(id: Long, revision: Long, result: ProfileActivation): Int

    @Query("UPDATE clash_profile SET activation = :result, rejected_revision = revision " +
        "WHERE id = :id AND selected = 1 AND revision = :revision AND url = :url AND url <> '' AND yaml_content = :refused")
    fun markRejected(id: Long, revision: Long, url: String, refused: String, result: ProfileActivation): Int

    @Query("UPDATE clash_profile SET yaml_content = :expected, yaml_backup = :expected, applied_yaml = :expected, " +
        "activation = :result, rejected_revision = revision, revision = revision + 1 " +
        "WHERE id = :id AND selected = 1 AND revision = :revision AND url = :url AND url <> '' " +
        "AND yaml_content = :refused AND :expected <> '' AND :expected <> yaml_content " +
        "AND (:running OR applied_yaml = :expected)")
    fun restoreAppliedYaml(
        id: Long, url: String, refused: String, expected: String, revision: Long,
        result: ProfileActivation = ProfileActivation.RestoredAfterRejection,
        running: Boolean = false,
    ): Int

    /**
     * Observable variants for the Compose UI, so a subscription edit propagates
     * to the home screen without an explicit "profile changed" signal.
     *
     * Multi-instance invalidation also publishes the VPN process's guarded
     * restoration of a refused download to the UI process.
     */
    @Query("SELECT * FROM clash_profile ORDER BY id ASC")
    fun observeAllRows(): Flow<List<ClashProfile>>

    @Query("SELECT * FROM clash_profile WHERE selected = 1 LIMIT 1")
    fun observeSelectedRow(): Flow<ClashProfile?>

    @Query("SELECT * FROM clash_profile WHERE id = :id")
    fun rowById(id: Long): ClashProfile?

    // Keep the normal single query wherever Android can fit the row. Only a measured
    // CursorWindow overflow switches to transactionally consistent bounded reads.
    fun getAll(): List<ClashProfile> = try {
        allRows()
    } catch (_: SQLiteBlobTooBigException) {
        readLargeRows(null, false)
    }

    fun getSelected(): ClashProfile? = try {
        selectedRow()
    } catch (_: SQLiteBlobTooBigException) {
        readLargeRows(null, true).firstOrNull()
    }

    fun getById(id: Long): ClashProfile? = try {
        rowById(id)
    } catch (_: SQLiteBlobTooBigException) {
        readLargeRows(id, false).singleOrNull()
    }

    @Query("SELECT COUNT(*) FROM clash_profile")
    fun profileChanges(): Flow<Int>

    fun observeAll(): Flow<List<ClashProfile>> = observeAllRows().catch { error ->
        if (error !is SQLiteBlobTooBigException) throw error
        emitAll(profileChanges().map { readLargeRows(null, false) }.flowOn(Dispatchers.IO))
    }

    fun observeSelected(): Flow<ClashProfile?> = observeSelectedRow().catch { error ->
        if (error !is SQLiteBlobTooBigException) throw error
        emitAll(profileChanges().map { readLargeRows(null, true).firstOrNull() }.flowOn(Dispatchers.IO))
    }

    @Query("SELECT id, name, url, '' AS yaml_content, selected, last_updated, tx, rx, selected_proxy, " +
        "'' AS yaml_backup, sub_upload, sub_download, sub_total, sub_expire, auto_update, update_interval_hours, " +
        "'' AS applied_yaml, revision, activation, applied_revision, rejected_revision FROM clash_profile " +
        "WHERE (:id IS NULL OR id = :id) AND (NOT :onlySelected OR selected = 1) ORDER BY id ASC")
    fun profileHeaders(id: Long?, onlySelected: Boolean): List<ClashProfile>

    @Query("SELECT COALESCE(substr(CAST(CASE :column WHEN 0 THEN yaml_content WHEN 1 THEN yaml_backup " +
        "ELSE applied_yaml END AS BLOB), :start, :size), zeroblob(0)) FROM clash_profile WHERE id = :id")
    fun yamlPart(id: Long, column: Int, start: Int, size: Int): ByteArray

    @Transaction
    fun readLargeRows(id: Long?, onlySelected: Boolean): List<ClashProfile> =
        profileHeaders(id, onlySelected).map { header ->
            fun body(column: Int): String {
                val bytes = ByteArrayOutputStream()
                val size = 256 * 1024
                do {
                    val part = yamlPart(header.id, column, bytes.size() + 1, size)
                    bytes.write(part)
                } while (part.size == size)
                // A chunk boundary can split a multibyte code point in the UTF-8 Room database.
                return bytes.toString(Charsets.UTF_8.name())
            }
            header.copy(yamlContent = body(0), yamlBackup = body(1), appliedYaml = body(2))
        }

    @Insert
    fun insert(profile: ClashProfile): Long

    @Update
    fun update(profile: ClashProfile)

    @Query("UPDATE clash_profile SET name = :name, url = :url WHERE id = :id")
    fun updateSource(id: Long, name: String, url: String)

    @Delete
    fun delete(profile: ClashProfile)

    @Query("UPDATE clash_profile SET selected = 0")
    fun deselectAll()

    /** Selects [id] and deselects every other row in one atomic statement. */
    @Query("UPDATE clash_profile SET selected = (id = :id) WHERE EXISTS(SELECT 1 FROM clash_profile AS wanted WHERE wanted.id = :id)")
    fun select(id: Long)

    @Query("UPDATE clash_profile SET tx = :tx, rx = :rx WHERE id = :id")
    fun updateTraffic(id: Long, tx: Long, rx: Long)

    @Query("UPDATE clash_profile SET selected_proxy = :proxyName WHERE id = :id")
    fun updateSelectedProxy(id: Long, proxyName: String)

    /**
     * Saves edited YAML, for local profiles only (no URL: file imports and
     * copies). A subscription's config belongs to its provider and every
     * download replaces it, so the app never writes it; the user edits a
     * copy instead. The guard is in the statement so it holds whatever the
     * caller checked.
     */
    @Query("UPDATE clash_profile SET yaml_content = :yaml, revision = revision + 1 " +
        "WHERE id = :id AND url = '' AND revision = :revision")
    fun updateYamlContent(id: Long, yaml: String, revision: Long): Int

    /** A legacy edited subscription can still be restored, but only to its own non-empty backup. */
    @Query("UPDATE clash_profile SET yaml_content = yaml_backup, revision = revision + 1, " +
        "activation = CASE WHEN url = '' THEN 'Unknown' ELSE 'Downloaded' END, rejected_revision = 0 " +
        "WHERE id = :id AND revision = :revision AND yaml_backup <> ''")
    fun revertYamlContent(id: Long, revision: Long): Int

    @Query(
        "UPDATE clash_profile SET auto_update = :enabled, update_interval_hours = :intervalHours WHERE id = :id",
    )
    fun updateAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int)

    /**
     * Stores a download, writing only the columns a fetch produces. The fetch
     * can take a minute, and writing back the whole row read before it would
     * undo whatever changed meanwhile: a profile switch (`selected` is per
     * row, so two rows would end up selected), the selected proxy, traffic,
     * the name or the auto-update schedule. Use [storeFetched].
     *
     * With [onlyIfUnedited] nothing is written if the config has local edits
     * by now, checked in the same statement.
     */
    @Query(
        "UPDATE clash_profile SET yaml_content = :yaml, yaml_backup = :backup, last_updated = :lastUpdated, " +
            "revision = revision + 1, rejected_revision = 0, " +
            "activation = CASE WHEN applied_yaml = :yaml AND :yaml <> '' THEN 'Applied' ELSE 'Downloaded' END, " +
            "sub_upload = :upload, sub_download = :download, sub_total = :total, sub_expire = :expire " +
            "WHERE id = :id AND (NOT :onlyIfUnedited OR yaml_content = yaml_backup)",
    )
    fun updateFetched(
        id: Long,
        yaml: String,
        lastUpdated: Long,
        upload: Long,
        download: Long,
        total: Long,
        expire: Long,
        onlyIfUnedited: Boolean,
        backup: String = yaml,
    ): Int
}

/** [ProfileDao.updateFetched] for a profile returned by `SubscriptionService.fetchSubscription`. */
fun ProfileDao.storeFetched(fetched: ClashProfile, onlyIfUnedited: Boolean = false) = with(fetched) {
    updateFetched(
        id,
        yamlContent,
        lastUpdated,
        userInfo.upload,
        userInfo.download,
        userInfo.total,
        userInfo.expire,
        onlyIfUnedited,
    )
}
