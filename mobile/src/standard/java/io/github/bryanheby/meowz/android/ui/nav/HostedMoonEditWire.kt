package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.rusttier.android.ui.MoonEditFailure

/** Translate the same-UID transport only. LocalMoonStore owns tokens, deadlines,
 * persistent failure states and the final check of the applied Moon definition. */
internal object HostedMoonEditWire {
    data class Edit(val world: String, val token: String, val args: JsonArray)

    /** pendingJson also contains in-flight edits. Emit just the selected operation. */
    fun pending(encoded: String, world: String? = null): List<Edit> {
        val all = Json.parseToJsonElement(encoded) as JsonArray
        return all.mapNotNull { row ->
            val edit = row as? JsonObject ?: return@mapNotNull null
            val id = edit.text("id") ?: return@mapNotNull null
            if (world != null && world != id) return@mapNotNull null
            val token = edit.text("token") ?: return@mapNotNull null
            Edit(id, token, JsonArray(listOf(edit)))
        }
    }

    fun deliver(
        token: String,
        reply: RustTierTrialCommandResult,
        confirm: (String, String) -> Boolean,
        reject: (String, MoonEditFailure) -> Unit,
    ) {
        if (reply is RustTierTrialCommandResult.Failure) {
            val reason = when (reply.reason) {
                "stale_owner" -> MoonEditFailure.Revoked
                "permission_denied", "invalid_request", "unsupported" -> MoonEditFailure.Rejected
                else -> MoonEditFailure.fromCode(reply.reason)
            }
            reject(token, reason)
            return
        }
        val value = (reply as? RustTierTrialCommandResult.Success)?.value as? JsonObject
        val results = value?.get("results") as? JsonObject
        val entries = value?.get("entries") as? JsonArray
        if (results?.get(token) == JsonNull && entries != null) {
            // An edit ACK alone is insufficient, particularly for removal. Never
            // synthesize an empty list if a readback is missing or malformed.
            if (confirm(token, entries.toString())) return
        }
        reject(token, MoonEditFailure.fromCode(results?.text(token)))
    }

    private fun JsonObject.text(name: String) =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
