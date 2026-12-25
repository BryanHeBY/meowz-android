// Atomic file store avoiding SharedPreferences cross-process caching for VPN services.
package org.rusttier.android.perapp

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

class AtomicPerAppStore(private val file: File) {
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
    fun loadResult(): LoadResult {
        if (!file.exists()) return LoadResult.Missing
        if (!file.isFile) {
            return LoadResult.Unreadable("Per-app routing path is not a regular file: $file")
        }
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return LoadResult.Unreadable("Cannot read per-app routing file: ${e.message}", e)
        } catch (e: SecurityException) {
            return LoadResult.Unreadable("Permission denied reading per-app routing file: ${e.message}", e)
        }
        if (text.isBlank()) {
            return LoadResult.Corrupt("Per-app routing file is empty")
        }
        return try {
            LoadResult.Valid(PerAppPolicy.fromJsonStrict(JSONObject(text)))
        } catch (e: PerAppPolicyException) {
            LoadResult.Corrupt(e.message ?: "Invalid per-app routing policy", e)
        } catch (e: JSONException) {
            LoadResult.Corrupt("Malformed per-app routing JSON: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            LoadResult.Corrupt(e.message ?: "Invalid per-app routing policy", e)
        }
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

    fun save(policy: PerAppPolicy) {
        val canonical = policy.normalized()
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Cannot create directory $parent")
        }
        val temp = File(file.path + ".tmp")
        try {
            temp.writeText(canonical.toJson().toString(), Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                throw IOException("Cannot atomically replace $file")
            }
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME = "per_app_routing.json"

        fun default(context: Context): AtomicPerAppStore =
            AtomicPerAppStore(File(context.applicationContext.noBackupFilesDir, DEFAULT_FILE_NAME))
    }
}
