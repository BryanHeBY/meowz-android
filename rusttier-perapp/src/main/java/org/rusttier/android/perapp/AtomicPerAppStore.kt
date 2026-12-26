// Atomic file store avoiding SharedPreferences cross-process caching for VPN services.
package org.rusttier.android.perapp

import android.content.Context
import android.os.UserManager
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

class AtomicPerAppStore private constructor(
    private val current: () -> File,
    private val deviceRoot: (() -> File)?,
    private val unlocked: () -> Boolean,
) {
    constructor(file: File) : this({ file }, null, { true })

    sealed interface LoadResult {
        data object Missing : LoadResult
        data class Valid(val policy: PerAppPolicy) : LoadResult
        data class Corrupt(val reason: String, val cause: Throwable? = null) : LoadResult
        data class Unreadable(val reason: String, val cause: Throwable? = null) : LoadResult
    }

    /**
     * Distinguishes first-install absence from corrupted or unreadable policy files
     * so callers never silently widen an allow/exclude policy to [PerAppMode.All].
     */
    fun loadResult(): LoadResult = try {
        locked { file, marker ->
            val saved = read(file)
            if (saved != null) {
                val policy = PerAppPolicy.fromJsonStrict(saved)
                markAuthoritative(marker)
                return@locked LoadResult.Valid(policy)
            }
            if (marker.length() != 0L) throw IOException("Saved per-app rules are missing")
            val policy = legacy(file.parentFile!!) ?: return@locked LoadResult.Missing
            replace(file, marker, policy)
            LoadResult.Valid(policy)
        }
    } catch (e: PerAppPolicyException) {
        LoadResult.Corrupt(e.message ?: "Invalid per-app routing policy", e)
    } catch (e: JSONException) {
        LoadResult.Corrupt("Malformed per-app routing JSON", e)
    } catch (e: IllegalArgumentException) {
        LoadResult.Corrupt("Invalid per-app routing data", e)
    } catch (e: Exception) {
        LoadResult.Unreadable("Cannot read or migrate per-app routing rules", e)
    }

    // File.exists() also returns false on access errors. Establish absence with the
    // parent listing, including the optional, never-created zerotier directory.
    private fun read(file: File): JSONObject? {
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: FileNotFoundException) {
            val parent = file.parentFile ?: throw e
            val listing = parent.list()
            if (listing != null && file.name !in listing) return null
            if (listing == null && parent.name == "zerotier" &&
                parent.parentFile?.list()?.contains(parent.name) == false) return null
            throw e
        }
        val reader = JSONTokener(text)
        val json = reader.nextValue() as? JSONObject ?: throw JSONException("Not an object")
        if (reader.nextClean() != '\u0000') throw JSONException("Unexpected trailing input")
        return json
    }

    // The former hosted reader checked its explicit RT policy, then only these two fields
    // from CE and DE overlay settings. A normal proxy policy was never a migration source.
    private fun legacy(root: File): PerAppPolicy? {
        val device = deviceRoot ?: return null
        fun rules(source: File, overlay: Boolean): PerAppPolicy? {
            val json = read(source) ?: return null
            if (overlay && !json.has("app_mode") && !json.has("packages")) return null
            val mode = PerAppMode.entries.singleOrNull { it.key == json.opt("app_mode") }
                ?: throw PerAppPolicyException("Invalid legacy app mode")
            val array = json.opt("packages") as? JSONArray
                ?: throw PerAppPolicyException("Missing legacy packages")
            if (array.length() > PerAppPolicy.MAX_PACKAGES) throw PerAppPolicyException("Too many legacy packages")
            val names = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val name = array.opt(index) as? String
                if (name == null || !PerAppPolicy.isValidPackageName(name)) {
                    throw PerAppPolicyException("Invalid legacy package at index $index")
                }
                names.add(name)
            }
            return PerAppPolicy(mode, names).normalized()
        }
        return rules(root.resolve("rusttier-app-rules.json"), overlay = false)
            ?: rules(root.resolve("zerotier/settings.json"), overlay = true)
            ?: rules(device().resolve("zerotier/settings.json"), overlay = true)
    }

    /**
     * Returns the default [PerAppMode.All] policy ONLY when the store file does not exist.
     * Throws [PerAppPolicyException] when the file is corrupt or unreadable.
     */
    fun load(): PerAppPolicy = when (val result = loadResult()) {
        LoadResult.Missing -> PerAppPolicy()
        is LoadResult.Valid -> result.policy
        is LoadResult.Corrupt -> throw PerAppPolicyException(result.reason, result.cause)
        is LoadResult.Unreadable -> throw PerAppPolicyException(result.reason, result.cause)
    }

    fun save(policy: PerAppPolicy) = locked { file, marker ->
        replace(file, marker, policy.normalized())
    }

    // One process lock and one kernel file lock cover the first read through publication.
    // A concurrent explicit save always wins over automatic migration.
    private fun <T> locked(block: (File, RandomAccessFile) -> T): T = synchronized(writes) {
        if (!unlocked()) throw IOException("Credential-protected app rules are unavailable")
        val file = current().absoluteFile
        if (file.isDirectory) throw IOException("Per-app routing path is a directory")
        val parent = requireNotNull(file.parentFile)
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("Cannot open app storage")
        RandomAccessFile(File(file.path + ".lock"), "rw").use { lock ->
            lock.channel.lock().use { block(file, lock) }
        }
    }

    private fun markAuthoritative(marker: RandomAccessFile) {
        if (marker.length() == 0L) {
            marker.write(1)
            marker.fd.sync()
        }
    }

    private fun replace(file: File, marker: RandomAccessFile, policy: PerAppPolicy) {
        val temp = File(file.path + ".tmp")
        try {
            temp.outputStream().use {
                it.write(policy.toJson().toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("Cannot atomically replace app rules")
            markAuthoritative(marker)
        } finally {
            if (temp.isFile) temp.delete()
        }
    }

    companion object {
        private val writes = Any()
        const val DEFAULT_FILE_NAME = "per_app_routing.json"

        internal fun withLegacy(
            credentialRoot: () -> File,
            deviceRoot: () -> File,
            unlocked: () -> Boolean,
        ) = AtomicPerAppStore({ credentialRoot().resolve(DEFAULT_FILE_NAME) }, deviceRoot, unlocked)

        fun default(context: Context): AtomicPerAppStore {
            val app = context.applicationContext
            return withLegacy(
                credentialRoot = { app.noBackupFilesDir },
                deviceRoot = { app.createDeviceProtectedStorageContext().noBackupFilesDir },
                unlocked = { !app.isDeviceProtectedStorage && app.getSystemService(UserManager::class.java)?.isUserUnlocked == true },
            )
        }
    }
}
