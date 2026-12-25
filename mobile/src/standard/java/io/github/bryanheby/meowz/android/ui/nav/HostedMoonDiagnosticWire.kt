package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal object HostedMoonDiagnosticWire {
    fun encode(request: HostedMoonRequest, cancel: Boolean, user: Boolean = false): String = buildJsonObject {
        put("op", if (cancel) "cancelHostedMoonDiagnostic" else "runHostedMoonDiagnostic")
        put("args", buildJsonObject {
            put("requestId", request.id)
            put("ownerInstallationSequence", request.authority.scope.installationSequence)
            if (cancel && user) put("cancelSource", "user")
            if (!cancel) {
                put("action", request.action.name.lowercase())
                put("target", target(request))
                if (request.action != HostedMoonAction.Latency) {
                    put("durationMs", request.durationMs)
                }
            }
        })
    }.toString()

    fun matchesProgress(request: HostedMoonRequest, owner: RustTierTrialUiOwnerKey, value: JsonObject): Boolean =
        value.numeric("version")?.longOrNull == 1L && value.text("requestId") == request.id &&
            value.numeric("owner")?.longOrNull == owner.attachment &&
            value.numeric("installation")?.longOrNull == request.authority.scope.installationSequence &&
            (value.numeric("epoch")?.longOrNull ?: 0L) > 0 && (value.numeric("binding")?.longOrNull ?: 0L) > 0 &&
            value.numeric("running")?.booleanOrNull == true && "terminal" !in value

    fun decode(request: HostedMoonRequest, response: String?): HostedMoonResult? {
        if (response == null || response.length > 262_144) return failed("unavailable")
        val envelope = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonObject ?: return failed("unavailable")
        if (envelope.numeric("ok")?.booleanOrNull == false && "value" !in envelope) {
            val reason = envelope.text("error") ?: "unavailable"
            if (request.action == HostedMoonAction.Latency && reason == "unauthorized" &&
                envelope.text("diagnostic") == "local_probe_membership_unconfirmed"
            ) {
                if (envelope.text("requestId") != request.id ||
                    envelope.numeric("ownerInstallationSequence")?.longOrNull != request.authority.scope.installationSequence
                ) return null
                return HostedMoonResult.Failed(HostedMoonFailure.Denied, localMembershipUnconfirmed = true)
            }
            if ("requestId" in envelope || "ownerInstallationSequence" in envelope) {
                if (!correlates(request, envelope)) return null
            }
            val report = reportFor(request, envelope)
            return failed(reason, report)
        }
        val result = RustTierTrialUiCommandWire.decode(response)
        if (result is RustTierTrialCommandResult.Failure) return failed(result.reason)
        val value = (result as? RustTierTrialCommandResult.Success)?.value as? JsonObject ?: return failed("unavailable")
        if (!correlates(request, value)) return null
        val report = reportFor(request, value)
        val terminal = report?.get("terminal") as? JsonObject
        val body = value["result"] as? JsonObject ?: return failed("unavailable")
        if (body["target"] != target(request)) return null
        return if (request.action == HostedMoonAction.Latency) {
            val elapsed = body.numeric("elapsedMs")?.longOrNull?.takeIf { it >= 0 }
            if (body.text("kind") != "probe_moon" || body.text("state") != "verified" || elapsed == null) failed("unconfirmed")
            else HostedMoonResult.Latency(elapsed, report?.toString())
        } else {
            val elapsed = body.numeric("latencyMs")?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
            val confirmed = terminal?.takeIf { it.text("outcome") == "Complete" && it.text("phase") == "measurement" }
            val upload = (body["upload"] as? JsonObject)?.direction(confirmed, "upload")
            val download = (body["download"] as? JsonObject)?.direction(confirmed, "download")
            val wantedUpload = request.action != HostedMoonAction.Download
            val wantedDownload = request.action != HostedMoonAction.Upload
            if (body.text("kind") != "measure_moon_speed" || body.text("state") != "complete" || (report != null && confirmed == null) || (elapsed == null && confirmed == null) ||
                wantedUpload != (upload != null) || wantedDownload != (download != null)
            ) HostedMoonResult.Failed(
                HostedMoonFailure.MeasurementUnconfirmed,
                exportReport = report?.takeIf { terminal?.text("outcome") == "MeasurementUnconfirmed" }?.toString(),
            )
            else HostedMoonResult.Speed(elapsed, upload, download, confirmed?.let { report.toString() })
        }
    }

    private fun target(request: HostedMoonRequest) = buildJsonObject {
        put("world", request.target.world)
        put("revision", request.target.revision.toString())
        put("root", request.target.root)
        put("endpoint", request.target.endpoint)
        put("network", request.authority.network)
    }

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.numeric(key: String): JsonPrimitive? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }

    private fun correlates(request: HostedMoonRequest, value: JsonObject): Boolean =
        value.text("requestId") == request.id &&
            value.numeric("ownerInstallationSequence")?.longOrNull == request.authority.scope.installationSequence

    private fun reportFor(request: HostedMoonRequest, value: JsonObject): JsonObject? {
        val tracked = value.numeric("sdkDiagnosticsVersion")?.longOrNull == 2L
        val report = (value["terminalDiagnostics"] as? JsonObject)
            ?.takeIf { it.toString().length <= if (tracked) 65_536 else 4_096 } ?: return null
        val terminal = report["terminal"] as? JsonObject ?: return null
        val action = if (request.action == HostedMoonAction.Latency) "Probe" else request.action.name
        return report.takeIf {
            report.numeric("schemaVersion")?.longOrNull == 1L &&
                terminal.text("action") == action && terminal.text("requestId")?.length == 36 &&
                if (tracked) {
                    val sdkRequest = value.text("sdkRequestId")
                    sdkRequest != null && sdkRequest == terminal.text("requestId") && report.text("requestId") == sdkRequest &&
                        report.text("action") == action && report.text("transport") == request.target.endpoint.substringBefore("://") &&
                        report.text("transport") in setOf("tcp", "udp") &&
                        ((report["events"] as? kotlinx.serialization.json.JsonArray)?.size ?: Int.MAX_VALUE) <= 192
                } else report.text("transport") == "moon"
        }
    }

    private fun JsonObject.direction(receipt: JsonObject?, direction: String): HostedMoonDirection? {
        val count = numeric("bytesReceived")?.longOrNull?.takeIf { it >= 0 } ?: return null
        val duration = numeric("durationMs")?.doubleOrNull?.takeIf { it.isFinite() && it > 0 } ?: return null
        if (receipt == null && count == 0L) return null
        if (receipt != null && (receipt.numeric("${direction}BytesReceived")?.longOrNull != count ||
                receipt.numeric("${direction}DurationMs")?.doubleOrNull != duration)
        ) return null
        return HostedMoonDirection(count, duration, confirmedZero = count == 0L && receipt != null)
    }

    private fun failed(reason: String, report: JsonObject? = null): HostedMoonResult.Failed {
        val terminal = report?.get("terminal") as? JsonObject
        val resolved = when {
            terminal?.text("phase") == "connect" && terminal.get("connectError") is JsonObject -> HostedMoonFailure.ConnectFailed
            terminal?.text("outcome") == "QualificationUnconfirmed" -> HostedMoonFailure.QualificationUnconfirmed
            terminal?.text("outcome") == "MeasurementUnconfirmed" -> HostedMoonFailure.MeasurementUnconfirmed
            else -> null
        }
        return HostedMoonResult.Failed(resolved ?: when (reason) {
            "permission_denied", "unauthorized" -> HostedMoonFailure.Denied
            "unsupported" -> HostedMoonFailure.Unsupported
            "dns-failed" -> HostedMoonFailure.DnsFailed
            "timeout", "timed-out" -> HostedMoonFailure.Timeout
            "target-changed" -> HostedMoonFailure.TargetChanged
            "stale_owner", "retired" -> HostedMoonFailure.Retired
            "cancelled" -> HostedMoonFailure.Cancelled
            "busy" -> HostedMoonFailure.Busy
            "unconfirmed", "measurement-unconfirmed", "qualification-required" -> HostedMoonFailure.Unconfirmed
            "no-receipt" -> HostedMoonFailure.NoReceipt
            else -> HostedMoonFailure.Unavailable
        }, exportReport = report?.takeUnless { terminal?.text("outcome") in setOf("Verified", "Complete") }?.toString())
    }
}
