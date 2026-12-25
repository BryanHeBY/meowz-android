package io.github.bryanheby.meowz.android.bg

import org.json.JSONArray
import org.json.JSONObject
import org.rusttier.android.HostedMoonSnapshot
import org.rusttier.android.HostedMoonTerminals

/** View-only facade for the reducer already owned by RustTierHostedSession. */
internal class HostedMoonSnapshotReadback(private val current: () -> Selection?) {
    data class Scope(val owner: Long, val installation: Long, val epoch: Long, val binding: Long)
    data class Selection(
        val scope: Scope,
        val request: HostedMoonTerminals.Request,
        val reducer: HostedMoonTerminals,
    )

    /** Screen remove/dispose stops polling only. It never calls the SDK's cancel function. */
    fun frame(selection: Selection): JSONObject? {
        if (current() !== selection) return null
        val snapshot = selection.reducer.snapshot(selection.request.id)
            ?.takeIf { it.request === selection.request } ?: return null
        val observations = JSONArray()
        for (event in snapshot.observations) {
            if (event.requestId != selection.request.id) return null
            val row = JSONObject().put("sequence", event.sequence)
                .put("phase", event.phase.name.lowercase(java.util.Locale.ROOT))
                .put("elapsedMs", event.elapsedMs)
            // A stage or RTT event legitimately has no sample.
            event.mbps?.let { row.put("mbps", it) }
            event.sampleSource?.let { row.put("sampleSource", it.name) }
            event.latencyMs?.let { row.put("latencyMs", it) }
            event.loadedLatencyMs?.let { row.put("loadedLatencyMs", it) }
            event.jitterMs?.let { row.put("jitterMs", it) }
            observations.put(row)
        }
        val scope = selection.scope
        val frame = JSONObject().put("version", 1).put("requestId", selection.request.id)
            .put("owner", scope.owner).put("installation", scope.installation)
            .put("epoch", scope.epoch).put("binding", scope.binding)
            .put("observations", observations).put("running", snapshot is HostedMoonSnapshot.Active)
        when (snapshot) {
            is HostedMoonSnapshot.Active -> frame.put("qualified", snapshot.qualified)
            is HostedMoonSnapshot.Finished -> {
                val terminal = snapshot.result.terminal
                val result = JSONObject().put("outcome", terminal.outcome.name).put("phase", terminal.phase)
                terminal.cancellation?.let { result.put("cancellation", it.name) }
                terminal.connectError?.let {
                    result.put("connectError", JSONObject().put("kind", it.kind).put("rawOsError", it.rawOsError))
                }
                terminal.upload?.let {
                    result.put("upload", JSONObject().put("bytesReceived", it.receivedBytes).put("durationMs", it.durationMs))
                }
                terminal.download?.let {
                    result.put("download", JSONObject().put("bytesReceived", it.receivedBytes).put("durationMs", it.durationMs))
                }
                terminal.roundTripMs?.let { result.put("roundTripMs", it) }
                frame.put("terminal", result)
            }
        }
        return frame.takeIf { current() === selection }
    }

    /** Export the exact SDK report, on user action, separately from frequent render frames. */
    fun exportCurrent(selection: Selection): String? {
        if (current() !== selection) return null
        if (selection.reducer.snapshot(selection.request.id)?.request !== selection.request) return null
        return selection.reducer.export(selection.request.id)?.takeIf { current() === selection }
    }
}
