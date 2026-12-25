package io.github.bryanheby.meowz.android.ksu

import android.content.Context
import android.content.SharedPreferences
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.preference.ThemeMode

/**
 * Pure client-side preferences for the KSU APK.
 *
 * Strictly NO business state (profiles, overrides, DNS, per-app rules, route
 * mode, traffic history) lives here — `/data/local/meowz/` in the daemon is
 * the single source of truth.
 */
class KsuLocalPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var socketPath: String
        get() = prefs.getString(KEY_SOCKET_PATH, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: KsuDaemonSnapshot.DEFAULT_KSU_SOCKET_PATH
        set(value) {
            val normalized = value.trim().ifEmpty { KsuDaemonSnapshot.DEFAULT_KSU_SOCKET_PATH }
            prefs.edit().putString(KEY_SOCKET_PATH, normalized).apply()
        }

    var themeMode: ThemeMode
        get() = ThemeMode.fromWire(prefs.getString(KEY_THEME_MODE, "").orEmpty())
        set(value) {
            prefs.edit().putString(KEY_THEME_MODE, value.toWire()).apply()
        }

    var showExitIp: Boolean
        get() = prefs.getBoolean(KEY_SHOW_EXIT_IP, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_EXIT_IP, value).apply()
        }

    fun resetSocketPath() {
        prefs.edit().remove(KEY_SOCKET_PATH).apply()
    }

    private companion object {
        const val PREFS_NAME = "meowz_ksu_prefs"
        const val KEY_SOCKET_PATH = "socket_path"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_SHOW_EXIT_IP = "show_exit_ip"
    }
}
