package io.github.bryanheby.meowz.android.bg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Optional evidence for a single hosted Moon speed action. It never authorizes a measurement. */
internal class HostedMoonPhaseReceipts(private val action: Scope, private val mode: Mode) {
    data class Scope(
        val request: String,
        val owner: Long,
        val installation: Long,
        val nativeEpoch: Long,
        val physicalEpoch: Long,
        val binding: Long,
    )

    /** Created on the owning callback lane when requestManagement returns the native ticket. */
    class Dispatch(val scope: Scope, val ticket: Long)

    enum class Mode(val upload: Boolean, val download: Boolean) {
        Upload(true, false), Download(false, true), Both(true, true),
    }

    data class Bytes(val upload: Long?, val download: Long?)
    enum class Proof(val wire: String) {
        Cold("cold"), Warm("warm"),
    }

    enum class Terminal(val wire: String) {
        Complete("complete"), Denied("unauthorized"),
    }

    data class Evidence(
        val state: Terminal,
        val proof: Proof? = null,
        val measurementStarted: Boolean = false,
        val received: Bytes? = null,
        val localMembershipRevoked: Boolean = false,
    ) {
        fun hasRequiredBytes(mode: Mode): Boolean = received?.let { bytes ->
            (if (mode.upload) bytes.upload?.let { it > 0 } == true else bytes.upload == null) &&
                (if (mode.download) bytes.download?.let { it > 0 } == true else bytes.download == null)
        } == true

        // All strings here are fixed labels constructed by this receiver. No identity or ticket is exported.
        fun logFields(): String = buildString {
            append("state=").append(state.wire)
            proof?.let { append(" proof=").append(it.wire) }
            if (measurementStarted) append(" measurement-started=true")
            if (localMembershipRevoked) append(" local-membership-revoked=true")
            received?.upload?.let { append(" upload-bytes=").append(it) }
            received?.download?.let { append(" download-bytes=").append(it) }
        }
    }

    private class Qualification(val ticket: Long, val proof: Proof)
    private var qualified: Qualification? = null
    private var retired = false

    fun retire() {
        retired = true
        qualified = null
    }

    fun acceptQualification(current: Scope?, dispatch: Dispatch, terminal: String): Boolean {
        if (!isCurrent(current) || qualified != null) return false
        val reply = match(dispatch, "qualify_moon_speed", terminal) ?: return false
        if (reply.result.text("state") != "confirmed" || reply.result["moonEndpoint"] != JsonPrimitive(true) ||
            reply.result.text("qualification") != dispatch.ticket.toString()
        ) return false
        val proof = when (reply.stages) {
            listOf("cache-miss", "core-credential-request-submitted", "credentials-verified") -> Proof.Cold
            listOf("cache-hit") -> Proof.Warm
            else -> return false
        }
        qualified = Qualification(dispatch.ticket, proof)
        return true
    }

    /** uiBytes is the result already decoded and accepted by the ordinary UI path. */
    fun acceptMeasurement(
        current: Scope?, dispatch: Dispatch, usedQualification: Long, terminal: String, uiBytes: Bytes,
    ): Evidence? {
        if (!isCurrent(current)) return null
        val qualification = qualified ?: return null
        if (usedQualification != qualification.ticket || dispatch.ticket == qualification.ticket) return null
        val reply = match(dispatch, "measure_moon_speed", terminal) ?: return null
        if (reply.result.text("state") != "complete" ||
            reply.receipt.text("qualification") != usedQualification.toString()
        ) return null
        val expectedStages = buildSet {
            if (mode.upload) add("upload-active")
            if (mode.download) add("download-active")
        }
        if (reply.stages.size != expectedStages.size || reply.stages.toSet() != expectedStages) return null
        if (mode.upload != (uiBytes.upload != null) || mode.download != (uiBytes.download != null)) return null
        if (!reply.result.matchesBytes("upload", uiBytes.upload) || !reply.result.matchesBytes("download", uiBytes.download)) return null
        retire()
        return Evidence(Terminal.Complete, qualification.proof, measurementStarted = true, received = uiBytes)
    }

    /** Root-side denial is not a local revocation event. A terminal without phases stays unclassified. */
    fun acceptDeniedQualification(current: Scope?, dispatch: Dispatch, terminal: String): Evidence? {
        if (!isCurrent(current) || qualified != null) return null
        val reply = match(dispatch, "qualify_moon_speed", terminal) ?: return null
        if (reply.result.text("state") != "unauthorized" || "qualification" in reply.result ||
            "upload" in reply.result || "download" in reply.result
        ) return null
        val revoked = when (reply.stages) {
            emptyList<String>() -> false
            listOf("local-membership-revoked") -> true
            else -> return null
        }
        retire()
        return Evidence(Terminal.Denied, localMembershipRevoked = revoked)
    }

    private fun isCurrent(current: Scope?): Boolean {
        if (current != action) retire()
        return !retired
    }

    private class Reply(val result: JsonObject, val receipt: JsonObject, val stages: List<String>)

    private fun match(dispatch: Dispatch, kind: String, raw: String): Reply? {
        if (dispatch.scope != action || dispatch.ticket <= 0 || raw.length > 16_384) return null
        val result = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        if (result.text("kind") != kind || result.text("token") != dispatch.ticket.toString() ||
            result.text("epoch") != action.nativeEpoch.toString()
        ) return null
        val receipt = result["phaseReceipt"] as? JsonObject ?: return null
        if (receipt["version"] != JsonPrimitive(1) || receipt.text("binding") != action.binding.toString()) return null
        val stages = receipt["stages"] as? JsonArray ?: return null
        if (stages.size > 3) return null
        return Reply(result, receipt, stages.map { stage ->
            (stage as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        })
    }

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.matchesBytes(direction: String, expected: Long?): Boolean {
        val directionResult = get(direction)
        if (expected == null) return directionResult == null || directionResult == JsonNull
        val received = (directionResult as? JsonObject)?.get("bytesReceived") as? JsonPrimitive
        return expected >= 0 && received?.takeUnless { it.isString }?.longOrNull == expected
    }
}
