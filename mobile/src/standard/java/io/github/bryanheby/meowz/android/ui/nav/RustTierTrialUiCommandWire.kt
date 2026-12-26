package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Wire encoding for the existing same-UID MeowZ service, never a grant or a VPN owner. */
internal object RustTierTrialUiCommandWire {
    private const val maxText = 262_144
    private val errors = setOf(
        "stale_owner", "missing_owner", "permission_denied", "invalid_request",
        "unsupported", "busy", "timeout", "backend_error",
    )

    fun encode(operation: HostedUiOperation, args: JsonElement, installation: Long?): String? {
        if (installation == null || installation <= 0L) return null
        return buildJsonObject {
            put("ownerInstallationSequence", installation)
            put("op", operation.name.replaceFirstChar { it.lowercaseChar() })
            put("args", args)
        }.toString().takeIf { it.length <= maxText }
    }

    fun decode(raw: String?): RustTierTrialCommandResult {
        if (raw == null) return RustTierTrialCommandResult.Failure("missing_owner")
        if (raw.length > maxText) return RustTierTrialCommandResult.Failure("backend_error")
        val json = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return RustTierTrialCommandResult.Failure("backend_error")
        val succeeded = (json["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        if (succeeded == true && "value" in json && "error" !in json) {
            return RustTierTrialCommandResult.Success(json["value"] ?: JsonNull)
        }
        if (succeeded == false && "value" !in json) {
            val error = (json["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (error != null && error in errors) return RustTierTrialCommandResult.Failure(error)
        }
        return RustTierTrialCommandResult.Failure("backend_error")
    }

    fun peerRefreshResult(requestId: String, result: RustTierTrialCommandResult): HostedPeerRefreshResult =
        when (result) {
            is RustTierTrialCommandResult.Success -> {
                val id = ((result.value as? JsonObject)?.get("requestId") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                if (id == requestId) HostedPeerRefreshResult.Success else HostedPeerRefreshResult.Failure
            }
            is RustTierTrialCommandResult.Failure -> when (result.reason) {
                "timeout" -> HostedPeerRefreshResult.Timeout
                "stale_owner" -> HostedPeerRefreshResult.Cancelled
                else -> HostedPeerRefreshResult.Failure
            }
        }
}

internal sealed interface RustTierTrialCommandResult {
    data class Success(val value: JsonElement) : RustTierTrialCommandResult
    data class Failure(val reason: String) : RustTierTrialCommandResult
}
