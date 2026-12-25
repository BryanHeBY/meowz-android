package io.github.bryanheby.meowz.android.net

import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Looks IPs up in the GeoX databases held in the engine home dir, from this
 * process and without the network. The VPN service seeds them on start, so
 * before its first start every answer is empty.
 */
class IpGeoLookup(private val dir: () -> File) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun lookup(ip: String): IpGeo = withContext(Dispatchers.IO) {
        val answer = MeowzAndroidCore.nativeLookupIp(dir().absolutePath, ip) ?: return@withContext IpGeo()
        try {
            json.decodeFromString(IpGeo.serializer(), answer)
        } catch (e: SerializationException) {
            IpGeo()
        }
    }
}
