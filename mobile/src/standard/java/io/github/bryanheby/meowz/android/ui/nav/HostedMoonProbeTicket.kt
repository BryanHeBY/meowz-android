package io.github.bryanheby.meowz.android.ui.nav

import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.rusttier.android.ui.MoonEndpointRow
import org.rusttier.android.ui.MoonEntry

/** One LocalMoonStore token covers a whole world, including all its per-endpoint Binder calls. */
internal class HostedMoonProbeTicket private constructor(
    private val world: String,
    private val revision: Long,
    private val requestId: String,
    val targets: List<MoonEndpointRow>,
) {
    companion object {
        // LocalMoonStore schedules its own 30s timeout before invoking the host.
        const val TIMEOUT_MS = 28_000L
        const val DRAIN_MS = 1_000L

        fun parse(moon: MoonEntry, endpoint: MoonEndpointRow?, requestJson: String): HostedMoonProbeTicket? {
            if (moon.queued || moon.removing || moon.waiting) return null
            val revision = moon.revision ?: return null
            val input = runCatching { Json.parseToJsonElement(requestJson) }.getOrNull() as? JsonObject ?: return null
            if (input["world"] != JsonPrimitive(moon.id) || input["revision"] != JsonPrimitive(revision)) return null
            val id = (input["requestId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (runCatching { UUID.fromString(id) }.getOrNull()?.toString() != id) return null
            val signed = moon.endpoints()
            val targets = if (endpoint == null) {
                // JSONObject.put(key, null) omits the two fields for a full sweep.
                if ("root" in input || "endpoint" in input || signed.isEmpty()) return null
                signed
            } else {
                if (endpoint !in signed || input["root"] != JsonPrimitive(endpoint.root) ||
                    input["endpoint"] != JsonPrimitive(endpoint.url)
                ) return null
                listOf(endpoint)
            }
            return HostedMoonProbeTicket(moon.id, revision, id, targets)
        }
    }

    fun transport(target: MoonEndpointRow, authority: HostedMoonDiagnosticsAuthority): HostedMoonRequest {
        require(target in targets)
        return HostedMoonRequest(
            id = UUID.randomUUID().toString(),
            authority = authority,
            target = HostedMoonTarget(world, revision, target.root, target.url),
            action = HostedMoonAction.Latency,
        )
    }

    suspend fun timeoutResponse(worker: Job): String {
        // The existing cancel RPC signals a request. Wait for its blocking Binder
        // call to actually unwind before the SDK starts another queued world.
        // Even a wedged worker must not consume the SDK's remaining 30s budget.
        withTimeoutOrNull(DRAIN_MS) { worker.join() }
        return response(failure = "timeout")
    }

    fun response(results: List<HostedMoonResult?> = emptyList(), failure: String? = null): String = buildJsonObject {
        put("id", world)
        put("revision", revision)
        put("requestId", requestId)
        val complete = failure == null && results.size == targets.size &&
            results.all { it is HostedMoonResult.Latency || it is HostedMoonResult.Failed }
        put("unavailable", !complete)
        if (failure != null) put("errorStage", failure)
        if (complete) put("results", JsonArray(targets.mapIndexed { index, target ->
            val result = results[index]
            buildJsonObject {
                put("root", target.root)
                put("endpoint", target.url)
                put("address", JsonNull)
                if (result is HostedMoonResult.Latency) {
                    put("outcome", "verified")
                    put("elapsedMs", result.elapsedMs)
                } else {
                    put("outcome", outcome((result as HostedMoonResult.Failed).reason))
                    put("elapsedMs", JsonNull)
                }
            }
        }))
    }.toString()

    private fun outcome(reason: HostedMoonFailure): String = when (reason) {
        HostedMoonFailure.Timeout -> "timed-out"
        HostedMoonFailure.DnsFailed -> "dns-failed"
        HostedMoonFailure.Denied -> "refused"
        HostedMoonFailure.Unconfirmed, HostedMoonFailure.QualificationUnconfirmed -> "unverified"
        else -> "unavailable"
    }
}
