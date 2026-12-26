package io.github.bryanheby.meowz.android.repo

import io.github.bryanheby.meowz.android.preference.DataStore
import io.github.bryanheby.meowz.android.preference.PerAppConfigStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import timber.log.Timber

/** Only a complete legacy pair may initialize an absent proxy policy. */
class PerAppRepository(
    private val json: Json = Json,
    private val store: PerAppConfigStore = PerAppConfigStore.default,
    private val legacy: () -> Pair<String?, String?> = DataStore::legacyPerApp,
) {
    suspend fun load(): PerAppConfig = withContext(Dispatchers.IO) { read() }

    internal fun read(): PerAppConfig {
        val stored = store.loadProxy {
            try {
                val (mode, encoded) = legacy()
                if (mode == null && encoded == null) return@loadProxy null
                if (mode == null || encoded == null) throw IOException("Incomplete legacy app rules")
                val packages = json.decodeFromString(ListSerializer(String.serializer()), encoded)
                PerAppConfigStore.Stored(mode, packages.toSet())
            } catch (error: Exception) {
                throw IOException("Cannot read legacy app rules", error)
            }
        } ?: return PerAppConfig()
        return PerAppConfig(requireNotNull(PerAppMode.from(stored.mode)), stored.packages)
    }

    /** A save succeeds only when the cross-process authoritative file is replaced. */
    suspend fun save(config: PerAppConfig) = withContext(Dispatchers.IO) {
        store.save(config.mode.key, config.packages)
        // Downgrade compatibility only. A preferences write must not determine
        // success: the running VPN process cannot see fresh preferences.
        try {
            DataStore.mirrorPerApp(
                config.mode.key, json.encodeToString(ListSerializer(String.serializer()), config.packages.toList()),
            )
        } catch (e: Exception) {
            Timber.w(e, "per-app legacy preferences update failed")
        }
    }
}
