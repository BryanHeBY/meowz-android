package io.github.bryanheby.meowz.android.logbook

import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Reads the engine's logbook from the database in the engine home, from this
 * process: the engine writes it in `:vpn`, and it stays readable after the VPN
 * stops.
 */
class LogbookReader(
    private val controller: () -> MeowzAndroidApi? = { null },
    private val dir: () -> File,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    /** See [MeowzAndroidCore.nativeReadLogbook]; throws [IOException] when the logbook cannot be read. */
    suspend fun read(
        before: Long = 0,
        since: Long = 0,
        limit: Int = 0,
        level: LogbookLevel? = null,
        kind: String? = null,
    ): LogbookPage = withContext(Dispatchers.IO) {
        val active = controller()
        val answer = if (active != null) {
            active.logbook(buildMap {
                if (before > 0) put("before", before.toString())
                if (since > 0) put("since", since.toString())
                if (limit > 0) put("limit", limit.toString())
                level?.let { put("level", it.wire) }
                kind?.let { put("kind", it) }
            })
        } else {
            MeowzAndroidCore.nativeReadLogbook(
                dir().absolutePath, before, since, limit, level?.wire.orEmpty(), kind.orEmpty(),
            ) ?: throw IOException("no answer from the engine library")
        }
        val page = try {
            json.decodeFromString(LogbookPage.serializer(), answer)
        } catch (e: SerializationException) {
            throw IOException(e.message, e)
        }
        page.error?.let { throw IOException(it) }
        page
    }
}
