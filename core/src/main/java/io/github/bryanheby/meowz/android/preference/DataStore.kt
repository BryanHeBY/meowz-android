package io.github.bryanheby.meowz.android.preference

import androidx.preference.PreferenceManager
import io.github.bryanheby.meowz.android.Core

object DataStore {
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(Core.deviceStorage)

    var serviceMode: String
        get() = prefs.getString("serviceMode", "vpn") ?: "vpn"
        set(value) = prefs.edit().putString("serviceMode", value).apply()

    var portProxy: Int
        get() = prefs.getInt("portProxy", 7890)
        set(value) = prefs.edit().putInt("portProxy", value).apply()

    var portLocalDns: Int
        get() = prefs.getInt("portLocalDns", 1053)
        set(value) = prefs.edit().putInt("portLocalDns", value).apply()

    internal fun legacyPerApp(): Pair<String?, String?> {
        val snapshot = prefs.all
        return (snapshot["perAppMode"] as String?) to (snapshot["perAppPackages"] as String?)
    }

    internal fun mirrorPerApp(mode: String, packages: String) {
        prefs.edit().putString("perAppMode", mode).putString("perAppPackages", packages).apply()
    }

    /** The UI asks for POST_NOTIFICATIONS once, ever; see `rememberNotificationPermissionRequest`. */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean("notificationPermissionAsked", false)
        set(value) = prefs.edit().putBoolean("notificationPermissionAsked", value).apply()

    /**
     * Home's exit-IP card. Opt-in: every lookup shows the user's public IP to
     * a third-party service. Off means the lookup services are never contacted.
     */
    var showExitIp: Boolean
        get() = prefs.getBoolean("showExitIp", false)
        set(value) = prefs.edit().putBoolean("showExitIp", value).apply()

    /** Light/dark override; a [ThemeMode] wire value. */
    var themeMode: String
        get() = prefs.getString("themeMode", "system") ?: "system"
        set(value) = prefs.edit().putString("themeMode", value).apply()

}
