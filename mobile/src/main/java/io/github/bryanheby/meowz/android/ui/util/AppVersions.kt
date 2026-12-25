package io.github.bryanheby.meowz.android.ui.util

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App and engine version strings.
 *
 * A plain class rather than something the ViewModel holds a Context for —
 * ViewModels outlive configuration changes, so a Context field there is a leak.
 */
class AppVersions(
    private val context: Context,
    private val readEngineVersion: suspend () -> String,
) {

    suspend fun read(): Pair<String, String> = withContext(Dispatchers.IO) {
        val app = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.versionCodeCompat()})"
        } catch (e: Exception) {
            // Dead-system binder failures too — a blank version beats an
            // uncaught-coroutine crash in SettingsViewModel's launch.
            ""
        }
        val engine = runCatching { readEngineVersion() }.getOrDefault("")
        app to engine
    }

    private fun PackageInfo.versionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            longVersionCode
        } else {
            @Suppress("DEPRECATION")
            versionCode.toLong()
        }
}
