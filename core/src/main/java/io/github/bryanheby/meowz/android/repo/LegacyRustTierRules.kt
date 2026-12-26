package io.github.bryanheby.meowz.android.repo

import android.content.Context
import android.os.UserManager
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import org.rusttier.android.perapp.AtomicPerAppStore
import org.rusttier.android.perapp.PerAppPolicy
import org.rusttier.android.perapp.PolicyRead

/** Import the previous MeowZ rules before either process first uses the SDK store. */
fun migrateLegacyRustTierRules(context: Context): AtomicPerAppStore {
    val app = context.applicationContext
    return migrateLegacyRustTierRules(
        unlocked = !app.isDeviceProtectedStorage && app.getSystemService(UserManager::class.java)?.isUserUnlocked == true,
        credentialRoot = { app.noBackupFilesDir },
        deviceRoot = { app.createDeviceProtectedStorageContext().noBackupFilesDir },
    )
}

private val legacyRulesLock = Any()

internal fun migrateLegacyRustTierRules(
    unlocked: Boolean,
    credentialRoot: () -> File,
    deviceRoot: () -> File,
): AtomicPerAppStore = synchronized(legacyRulesLock) {
    if (!unlocked) throw IOException("Credential-protected app rules are unavailable")
    val root = credentialRoot()
    val store = AtomicPerAppStore(root.resolve(AtomicPerAppStore.DEFAULT_FILE_NAME))
    // The UI and :vpn must finish importing before either can publish a user edit.
    // This marker belongs to MeowZ. The SDK owns all policy reads and writes.
    RandomAccessFile(root.resolve("rusttier-app-rules.migration"), "rw").use { marker ->
        marker.channel.lock().use {
            when (store.read()) {
                PolicyRead.Missing -> {
                    // The old MeowZ store also recorded a successful write in this file.
                    if (marker.length() != 0L || root.resolve("per_app_routing.json.lock").length() != 0L) {
                        throw IOException("Saved per-app rules are missing")
                    }
                    val policy = legacyPolicy(root.resolve("rusttier-app-rules.json"))
                        ?: legacyPolicy(root.resolve("zerotier/settings.json"), overlay = true)
                        ?: legacyPolicy(deviceRoot().resolve("zerotier/settings.json"), overlay = true)
                        ?: return store
                    store.save(policy)
                }
                is PolicyRead.Valid, PolicyRead.Corrupt -> Unit
                PolicyRead.Unavailable -> return store
            }
            if (marker.length() == 0L) {
                marker.write(1)
                marker.fd.sync()
            }
        }
    }
    store
}

private fun legacyPolicy(file: File, overlay: Boolean = false): PerAppPolicy? {
    val text = try {
        file.readBytes().decodeToString(throwOnInvalidSequence = true)
    } catch (missing: FileNotFoundException) {
        // Only confirmed absence permits consulting a lower-priority source.
        val parent = file.parentFile ?: throw missing
        if (parent.list()?.contains(file.name) == false) return null
        if (overlay && parent.parentFile?.list()?.contains(parent.name) == false) return null
        throw missing
    }
    try {
        val reader = JSONTokener(text)
        val legacy = reader.nextValue() as? JSONObject ?: throw JSONException("Expected an object")
        if (reader.nextClean() != '\u0000') throw JSONException("Unexpected trailing input")
        if (overlay && !legacy.has("app_mode") && !legacy.has("packages")) return null
        return PerAppPolicy.fromJson(
            JSONObject().put("mode", legacy.opt("app_mode")).put("packages", legacy.opt("packages")),
        )
    } catch (invalid: JSONException) {
        throw IOException("Malformed legacy RustTier app rules", invalid)
    } catch (invalid: IllegalArgumentException) {
        throw IOException("Invalid legacy RustTier app rules", invalid)
    }
}
