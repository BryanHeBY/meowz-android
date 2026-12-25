package io.github.bryanheby.meowz.android.bg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Observes a terminal for one opted-in signed TCP probe. It has no effect on policy or UI state. */
internal class HostedMoonProbeReceipts(private val dispatch: HostedMoonPhaseReceipts.Dispatch) {
    private var consumed = false

    fun accept(current: HostedMoonPhaseReceipts.Scope?, terminal: String): List<String>? {
        if (consumed) return null
        consumed = true
        val scope = dispatch.scope
        if (current != scope || dispatch.ticket <= 0 || terminal.length > 16_384) return null
        val reply = runCatching { Json.parseToJsonElement(terminal) }.getOrNull() as? JsonObject ?: return null
        if (reply.text("kind") != "probe_moon" || reply.text("token") != dispatch.ticket.toString() ||
            reply.text("epoch") != scope.nativeEpoch.toString() || reply.text("state") !in TERMINALS
        ) return null
        val receipt = reply["probeReceipt"] as? JsonObject ?: return null
        if (receipt.keys != RECEIPT_KEYS || receipt["version"] != JsonPrimitive(1) ||
            receipt.text("binding") != scope.binding.toString()
        ) return null
        val attempts = receipt["attempts"] as? JsonArray ?: return null
        if (attempts.size !in 1..8) return null
        return attempts.mapIndexed { index, item ->
            val attempt = item as? JsonObject ?: return null
            if (attempt.keys != STAGE_KEYS) return null
            val fields = STAGES.map { name ->
                val state = attempt.text(name)?.takeIf(VALUES::contains) ?: return null
                "$name=$state"
            }
            "attempt=${index + 1} " + fields.joinToString(" ")
        }
    }

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        private val TERMINALS = setOf("verified", "refused", "unverified", "unavailable", "timed-out", "timeout")
        private val RECEIPT_KEYS = setOf("version", "binding", "attempts")
        private val STAGES = listOf("socket", "hostGate", "protect", "bind", "connect", "preface", "identity")
        private val STAGE_KEYS = STAGES.toSet()
        private val VALUES = setOf("unknown", "started", "complete", "failed", "refused", "timed-out")
    }
}
