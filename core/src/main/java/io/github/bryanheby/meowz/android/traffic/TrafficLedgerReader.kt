package io.github.bryanheby.meowz.android.traffic

import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Reads the engine's traffic ledger from the database in the engine home,
 * from this process: the engine writes it in `:vpn` about once a minute, and
 * it stays readable after the VPN stops.
 */
class TrafficLedgerReader(
    private val controller: () -> MeowzAndroidApi? = { null },
    private val dir: () -> File,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    suspend fun read(
        from: Long,
        to: Long,
        by: TrafficGroup,
        host: String? = null,
        app: String? = null,
        policy: String? = null,
        network: String? = null,
    ): TrafficReport = withContext(Dispatchers.IO) {
        val start = LocalDate.ofEpochDay(from).toString()
        val end = LocalDate.ofEpochDay(to).toString()
        val active = controller()
        val answer = if (active != null) {
            active.trafficLedger(buildMap {
                put("from", start)
                put("to", end)
                put("by", by.wire)
                host?.let { put("host", it) }
                app?.let { put("app", it) }
                policy?.let { put("policy", it) }
                network?.let { put("interface", it) }
            })
        } else {
            MeowzAndroidCore.nativeReadTraffic(
                dir().absolutePath, start, end, by.wire,
                host.orEmpty(), app.orEmpty(), policy.orEmpty(), network.orEmpty(),
            ) ?: throw IOException("no answer from the engine library")
        }
        val report = try {
            json.decodeFromString(TrafficReport.serializer(), answer)
        } catch (e: SerializationException) {
            throw IOException(e.message, e)
        }
        report.error?.let { throw IOException(it) }
        report
    }

    /** Deletes everything the ledger holds; false when it could not. */
    suspend fun clear(): Boolean = withContext(Dispatchers.IO) {
        val active = controller()
        if (active == null) return@withContext MeowzAndroidCore.nativeClearTraffic(dir().absolutePath)
        try {
            active.clearTrafficLedger()
            true
        } catch (_: IOException) {
            false
        }
    }
}
