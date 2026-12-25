package io.github.bryanheby.meowz.android.logbook

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class LogbookLevel(val wire: String) {
    @SerialName("info") Info("info"),
    @SerialName("warning") Warning("warning"),
    @SerialName("error") Error("error"),
}

/** One logbook entry, as the engine stores it (`meow_common::logbook::Entry`). */
@Serializable
data class LogbookEntry(
    val id: Long,
    val rev: Long = 0,
    val time: String,
    val last: String? = null,
    val count: Int = 1,
    val kind: String,
    val level: LogbookLevel = LogbookLevel.Info,
    val subject: String = "",
    val message: String,
    val fields: JsonObject = JsonObject(emptyMap()),
)

/** One page of entries, newest first. */
@Serializable
data class LogbookPage(
    val entries: List<LogbookEntry> = emptyList(),
    val rev: Long = 0,
    val more: Boolean = false,
    val error: String? = null,
)
