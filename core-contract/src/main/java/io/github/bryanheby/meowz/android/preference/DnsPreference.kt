package io.github.bryanheby.meowz.android.preference

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class SavedDnsPreference(
    val settings: DnsSettings = DnsSettings(),
    val invalid: Boolean = false,
)

class DnsPreference(
    private val loadSaved: suspend () -> SavedDnsPreference,
    private val commit: suspend (String, Long) -> String?,
    private val readStatus: suspend () -> String?,
) {
    suspend fun load(): SavedDnsPreference = withContext(Dispatchers.IO) { loadSaved() }

    suspend fun save(settings: DnsSettings, selectedProfileId: Long?): DnsIssue? = withContext(Dispatchers.IO) {
        commit(settings.encode(), selectedProfileId ?: 0)?.let(DnsIssue::fromWire)
    }

    suspend fun status(): DnsStatus? = withContext(Dispatchers.IO) {
        readStatus()?.let { Json.decodeFromString(DnsStatus.serializer(), it) }
    }
}
