package io.github.bryanheby.meowz.android.bg

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.rusttier.android.HostedManagement
import org.rusttier.android.HostedMoonMeasurementMode
import org.rusttier.android.HostedMoonTarget
import org.rusttier.android.RustTierHostedSession
import org.rusttier.android.HostedMoonTerminals
import org.rusttier.android.HostedMoonSnapshot
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicReference

/** Management requests belong to the same hosted owner as the installed packet reader. */
// Only constructed behind RustTierHostedSession.open's SDK_INT >= 33 gate.
@android.annotation.SuppressLint("NewApi")
internal class HostedPeerMoonManagement(
    private val session: () -> RustTierHostedSession?,
    private val installed: () -> Boolean,
    private val ownerGeneration: Long,
    private val currentMoonBinding: () -> Long?,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Mutex()
    private val callbacks = HostedManagementReplies<JSONObject>()
    private val editResults = linkedMapOf<String, Any>() // Only the request lane mutates this map.
    private var polling: Job? = null
    private var lastPoll = 0L
    @Volatile private var observing = false
    @Volatile private var peers: String? = null
    @Volatile private var moonEvent: String? = null
    @Volatile private var moonSequence = 0L
    @Volatile var ready = false
        private set
    @Volatile private var installationSequence: Long? = null
    @Volatile private var moonAuthority: MoonAuthority? = null
    private val moonRequest = AtomicReference<MoonRequest?>(null)

    fun observe(available: Boolean, visible: Boolean, installation: Long?) {
        val currentInstallation = installation.takeIf { available }
        if (installationSequence != currentInstallation) {
            invalidateMoonDiagnostics()
            installationSequence = currentInstallation
        }
        observing = available && visible
        if (!observing) peers = null
        if (!available) {
            ready = false
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (polling?.isActive == true || now - lastPoll < 1_000L) return
        lastPoll = now
        polling = scope.launch {
            requests.withLock {
                val runtime = session()?.takeIf { installed() } ?: return@withLock
                val lease = runtime.management() as? HostedManagement.Ready
                ready = lease != null && installed()
                if (lease == null || !ready) return@withLock
                if (observing) readPeers(runtime, lease)
                if (moonRequest.get() == null) readMoons(runtime, lease)
                val current = installationSequence
                if (current != null && moonAuthority?.epoch != lease.epoch) {
                    val answer = request(runtime, lease, send = { runtime.moonDiagnostics(lease) }).payload
                    if (installed() && installationSequence == current && answer?.opt("kind") == "moon_diagnostics" &&
                        answer.opt("state") == "supported" && answer.opt("version") == 1
                    ) moonAuthority = MoonAuthority(current, lease.epoch,
                        phaseReceipts = answer.opt("phaseReceipts") == 1, probeReceipts = answer.opt("probeReceipts") == 1,
                        terminalReceipts = answer.opt("terminalReceipts") == 1,
                        parallelPeerRefresh = answer.opt("concurrentReads") == 1,
                        liveProgress = answer.opt("liveProgress") == 1)
                }
            }
        }
    }

    fun decorate(connection: JSONObject, available: Boolean) {
        val observed = peers.takeIf { available && ready && observing }
        connection.put("peers", observed?.let(::JSONArray) ?: JSONArray())
        connection.put("peersObserved", observed != null)
        connection.put("hostedMoonProgress", activeProgress().takeIf { available && ready })
        connection.put("hostedPeerState", when {
            !available || !ready -> "unavailable"
            observed == null -> "loading"
            observed == "[]" -> "empty"
            else -> "observed"
        })
    }

    fun events(generation: Long): JSONArray = synchronized(this) {
        val payload = moonEvent ?: return@synchronized JSONArray()
        JSONArray().put(JSONObject().put("eventSeq", moonSequence).put("kind", "moons")
            .put("ownerAttachment", generation).put("ownerSelectionGeneration", generation)
            .put("ownerPhysicalEpoch", generation).put("payload", JSONObject(payload)))
    }

    fun publish(encoded: String) {
        if (!installed() || encoded.length > 128 * 1024) return
        val reply = runCatching { JSONObject(encoded) }.getOrNull() ?: return
        val epoch = reply.optString("epoch").toLongOrNull() ?: return
        val token = reply.optString("token").toLongOrNull() ?: return
        callbacks.publish(epoch, token, reply.optString("kind"), reply)
    }

    fun retire() {
        observing = false
        ready = false
        peers = null
        invalidateMoonDiagnostics()
        scope.cancel()
    }

    fun invalidateMoonDiagnostics() {
        installationSequence = null
        callbacks.invalidate()
        val retired = moonAuthority
        moonAuthority = null
        moonRequest.getAndSet(null)?.job?.cancel()
        trackedMoon.set(null)
        if (retired?.phaseReceipts == true) {
            android.util.Log.i("MeowzHostedMoon", "client-moon-scope owner=$ownerGeneration" +
                " installation=${retired.installation} epoch=${retired.epoch} state=retired")
        }
    }

    fun supportsMoonDiagnostics(installation: Long): Boolean =
        installed() && moonAuthority?.installation == installation

    suspend fun command(op: String, args: Any?, installation: Long, network: String): String = withContext(Dispatchers.IO) {
        when (op) {
            "refreshPeers" -> if (moonRequest.get() != null && moonAuthority?.parallelPeerRefresh != true)
                failure("busy")
            else withTimeoutOrNull(12_000L) { dispatch(op, args) } ?: failure("timeout")
            "runHostedMoonDiagnostic" -> runMoonDiagnostic(args, installation, network)
            "cancelHostedMoonDiagnostic" -> cancelMoonDiagnostic(args, installation)
            else -> dispatch(op, args)
        }
    }

    private data class MoonAuthority(
        val installation: Long, val epoch: Long, val phaseReceipts: Boolean, val probeReceipts: Boolean,
        val terminalReceipts: Boolean, val parallelPeerRefresh: Boolean, val liveProgress: Boolean,
    )
    private data class MoonRequest(
        val id: String, val installation: Long, val job: Deferred<String>,
        val cancellation: AtomicReference<HostedMoonTerminals.Cancellation?> = AtomicReference(null),
    )
    private data class TrackedMoon(
        val call: MoonRequest, val selection: HostedMoonSnapshotReadback.Selection,
        val runtime: RustTierHostedSession, val lease: HostedManagement.Ready, val target: HostedMoonTarget,
    )
    private val trackedMoon = AtomicReference<TrackedMoon?>(null)
    private val readback = HostedMoonSnapshotReadback {
        trackedMoon.get()?.takeIf { matches(it) }?.selection
    }
    private fun matches(tracked: TrackedMoon): Boolean {
        val scope = tracked.selection.scope
        return installed() && moonRequest.get() === tracked.call && session() === tracked.runtime &&
            moonAuthority?.installation == scope.installation && moonAuthority?.epoch == scope.epoch &&
            currentMoonBinding() == scope.binding
    }

    private fun activeProgress(): JSONObject? {
        val tracked = trackedMoon.get() ?: return null
        val result = readback.frame(tracked.selection) ?: return null
        if (!result.optBoolean("running") || !matches(tracked)) return null
        return result.put("requestId", tracked.call.id)
    }

    private fun cancelMoonDiagnostic(args: Any?, installation: Long): String {
        val id = (args as? JSONObject)?.opt("requestId") as? String ?: return failure("invalid_request")
        val call = moonRequest.get()?.takeIf { it.id == id && it.installation == installation } ?: return success()
        val source = if ((args as JSONObject).opt("cancelSource") == "user") HostedMoonTerminals.Cancellation.UserButton
            else HostedMoonTerminals.Cancellation.ScopeChanged
        call.cancellation.compareAndSet(null, source)
        return success()
    }

    private suspend fun runMoonDiagnostic(args: Any?, installation: Long, network: String): String {
        val value = args as? JSONObject ?: return failure("invalid_request")
        val id = (value.opt("requestId") as? String)?.takeIf(TOKEN::matches) ?: return failure("invalid_request")
        if (!supportsMoonDiagnostics(installation)) return failure("stale_owner")
        val target = value.optJSONObject("target") ?: return failure("invalid_request")
        val world = (target.opt("world") as? String)?.takeIf(WORLD::matches) ?: return failure("invalid_request")
        val revision = (target.opt("revision") as? String)?.takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true }
            ?: return failure("invalid_request")
        val root = (target.opt("root") as? String)?.takeIf(PEER::matches) ?: return failure("invalid_request")
        val endpoint = (target.opt("endpoint") as? String)?.takeIf { it.length in 1..512 } ?: return failure("invalid_request")
        if (target.opt("network") != network) return failure("unauthorized")
        val selected = HostedMoonTarget(world, revision, root, endpoint, network)
        val action = value.opt("action") as? String ?: return failure("invalid_request")
        val mode = when (action) {
            "latency" -> null
            "upload" -> HostedMoonMeasurementMode.Upload
            "download" -> HostedMoonMeasurementMode.Download
            "both" -> HostedMoonMeasurementMode.Both
            else -> return failure("invalid_request")
        }
        val durationMs = if (mode == null) 0 else parseMoonDurationMs(value) ?: return failure("invalid_request")
        val initial = moonAuthority ?: return failure("stale_owner")
        if (!initial.terminalReceipts || !initial.liveProgress) return failure("unsupported")
        lateinit var call: MoonRequest
        val job = scope.async(start = CoroutineStart.LAZY) {
            if (initial.parallelPeerRefresh) runTrackedMoon(call, initial, selected, mode, durationMs)
            else requests.withLock { runTrackedMoon(call, initial, selected, mode, durationMs) }
        }
        call = MoonRequest(id, installation, job)
        if (!moonRequest.compareAndSet(null, call)) {
            job.cancel()
            return failure("busy")
        }
        return try {
            job.await()
        } catch (_: CancellationException) {
            failure("cancelled")
        } finally {
            job.cancel()
            moonRequest.compareAndSet(call, null)
            trackedMoon.get()?.takeIf { it.call === call }?.let { trackedMoon.compareAndSet(it, null) }
        }
    }

    private suspend fun runTrackedMoon(
        call: MoonRequest,
        authority: MoonAuthority,
        target: HostedMoonTarget,
        mode: HostedMoonMeasurementMode?,
        durationMs: Int,
    ): String {
        val runtime = session() ?: return failure("stale_owner")
        val lease = runtime.management() as? HostedManagement.Ready ?: return failure("stale_owner")
        val binding = currentMoonBinding() ?: return failure("stale_owner")
        if (moonAuthority !== authority || !installed() || lease.epoch != authority.epoch ||
            call.installation != authority.installation
        ) return failure("stale_owner")
        val terms = runtime.trackedMoonTerminals(lease, target, binding) ?: return failure("stale_owner")
        val action = when (mode) {
            null -> HostedMoonTerminals.Action.Probe
            HostedMoonMeasurementMode.Upload -> HostedMoonTerminals.Action.Upload
            HostedMoonMeasurementMode.Download -> HostedMoonTerminals.Action.Download
            HostedMoonMeasurementMode.Both -> HostedMoonTerminals.Action.Both
        }
        val request = terms.begin(action, SystemClock.elapsedRealtime(), if (mode == null) 0 else durationMs)
        val awaitTimeoutMs = if (mode == null) 37_000L else maxOf(37_000L, durationMs * 2L + 17_000L)
        val selection = HostedMoonSnapshotReadback.Selection(
            HostedMoonSnapshotReadback.Scope(ownerGeneration, call.installation, authority.epoch, binding), request, terms,
        )
        val tracked = TrackedMoon(call, selection, runtime, lease, target)
        if (!trackedMoon.compareAndSet(null, tracked)) return failure("busy")

        fun scoped() = matches(tracked)
        fun cancel(source: HostedMoonTerminals.Cancellation) {
            runtime.cancelTrackedMoonRequest(lease, target, binding, request, source)
        }
        suspend fun await(leg: HostedMoonTerminals.Leg): String? {
            if (!scoped()) return "stale_owner"
            call.cancellation.get()?.let {
                cancel(it)
                return null
            }
            val token = runtime.submitTrackedMoonRequest(lease, target, binding, request, leg,
                liveProgress = leg == HostedMoonTerminals.Leg.Measurement && authority.liveProgress)
            if (token == null) {
                terms.finishLocalFailure(request, HostedMoonTerminals.LocalFailure.Busy, SystemClock.elapsedRealtime())
                return null
            }
            val result = withTimeoutOrNull(awaitTimeoutMs) {
                while (scoped()) {
                    when (val current = terms.snapshot(request.id)) {
                        is HostedMoonSnapshot.Finished -> return@withTimeoutOrNull "ready"
                        is HostedMoonSnapshot.Active -> {
                            val stopping = call.cancellation.get()
                            if (stopping != null) {
                                cancel(stopping)
                                return@withTimeoutOrNull "ready"
                            }
                            if (leg == HostedMoonTerminals.Leg.Qualification && current.qualified) return@withTimeoutOrNull "qualified"
                        }
                        null -> return@withTimeoutOrNull "stale_owner"
                    }
                    delay(30)
                }
                "stale_owner"
            }
            if (result == null && scoped()) {
                terms.finishLocalFailure(request, HostedMoonTerminals.LocalFailure.Timeout, SystemClock.elapsedRealtime())
                runtime.cancelManagement(lease, token)
                return "no-receipt"
            }
            return result
        }
        try {
            var last = await(if (mode == null) HostedMoonTerminals.Leg.Probe else HostedMoonTerminals.Leg.Qualification)
            if (last == "qualified") {
                android.util.Log.i("MeowzHostedMoon", "native-speed-reply installation=${call.installation} phase=qualification state=confirmed")
                last = await(HostedMoonTerminals.Leg.Measurement)
            }
            if (!scoped()) return failure("stale_owner")
            val snapshot = terms.snapshot(request.id) as? HostedMoonSnapshot.Finished ?: return failure(last ?: "no-receipt")
            val terminal = snapshot.result.terminal
            val report = readback.exportCurrent(selection)?.let { JSONObject(it) } ?: return failure("no-receipt")
            val context = JSONObject().put("requestId", call.id).put("ownerInstallationSequence", call.installation)
                .put("sdkDiagnosticsVersion", 2).put("sdkRequestId", request.id).put("terminalDiagnostics", report)
            val body = JSONObject().put("target", JSONObject().put("world", target.world).put("revision", target.revision)
                .put("root", target.root).put("endpoint", target.endpoint).put("network", target.network))
            when (terminal.outcome) {
                HostedMoonTerminals.Outcome.Verified -> {
                    body.put("kind", "probe_moon").put("state", "verified").put("elapsedMs", terminal.probeElapsedMs)
                }
                HostedMoonTerminals.Outcome.Complete -> {
                    body.put("kind", "measure_moon_speed").put("state", "complete").put("latencyMs", terminal.roundTripMs)
                    terminal.upload?.let { body.put("upload", JSONObject().put("bytesReceived", it.receivedBytes).put("durationMs", it.durationMs)) }
                    terminal.download?.let { body.put("download", JSONObject().put("bytesReceived", it.receivedBytes).put("durationMs", it.durationMs)) }
                }
                else -> {
                    val code = if (last == "no-receipt") last else when (terminal.outcome) {
                        HostedMoonTerminals.Outcome.Denied -> "unauthorized"
                        HostedMoonTerminals.Outcome.QualificationUnconfirmed -> "qualification-required"
                        HostedMoonTerminals.Outcome.MeasurementUnconfirmed -> "measurement-unconfirmed"
                        HostedMoonTerminals.Outcome.Timeout -> "timeout"
                        HostedMoonTerminals.Outcome.Cancelled -> "cancelled"
                        HostedMoonTerminals.Outcome.ScopeChanged -> "retired"
                        HostedMoonTerminals.Outcome.Unsupported -> "unsupported"
                        HostedMoonTerminals.Outcome.Busy -> "busy"
                        else -> "unavailable"
                    }
                    android.util.Log.i("MeowzHostedMoon", "tracked terminal phase=${terminal.phase} outcome=$code")
                    return context.put("ok", false).put("error", code).toString()
                }
            }
            android.util.Log.i("MeowzHostedMoon", "tracked terminal phase=${terminal.phase} outcome=${terminal.outcome}")
            return success(context.put("result", body))
        } finally {
            if (terms.snapshot(request.id) is HostedMoonSnapshot.Active && scoped()) {
                cancel(HostedMoonTerminals.Cancellation.ScopeChanged)
            }
            trackedMoon.compareAndSet(tracked, null)
        }
    }

    private suspend fun dispatch(op: String, args: Any?): String = requests.withLock {
        val runtime = session()?.takeIf { installed() } ?: return@withLock failure("stale_owner")
        val lease = runtime.management() as? HostedManagement.Ready ?: return@withLock failure("missing_owner")
        when (op) {
            "refreshPeers" -> {
                val id = (args as? JSONObject)?.opt("requestId") as? String
                if (id == null || !TOKEN.matches(id)) return@withLock failure("invalid_request")
                val failed = readPeers(runtime, lease)
                if (failed != null) failure(failed)
                else if (!observing || !installed()) failure("stale_owner")
                else success(JSONObject().put("requestId", id))
            }
            "viewMoons" -> if (moonRequest.get() != null) failure("busy")
                else {
                    val (encoded, err) = readMoonsWithPayload(runtime, lease)
                    if (err != null) failure(err)
                    else success(encoded?.let(::JSONObject) ?: JSONObject())
                }
            "updateMoons" -> if (moonRequest.get() != null) failure("busy")
                else updateMoons(runtime, lease, args)
            else -> failure("unsupported")
        }
    }

    private suspend fun readPeers(runtime: RustTierHostedSession, lease: HostedManagement.Ready): String? {
        if (!observing) return "stale_owner"
        val result = request(runtime, lease) { runtime.observePeers(lease) }
        val reply = result.payload ?: return result.error
        if (!observing || !installed()) return "stale_owner"
        if (reply.optString("state") !in setOf("observed", "empty")) return "backend_error"
        val observed = reply.optJSONArray("peers") ?: return "backend_error"
        val rows = JSONArray()
        for (index in 0 until observed.length()) {
            val peer = observed.optJSONObject(index) ?: return "backend_error"
            val id = peer.optString("id").takeIf(PEER::matches) ?: return "backend_error"
            val role = peer.optString("role").takeIf { it in setOf("Leaf", "Moon", "Planet") } ?: return "backend_error"
            val paths = peer.optJSONArray("paths") ?: return "backend_error"
            val direct = (0 until paths.length()).any {
                val path = paths.optJSONObject(it)
                path?.optBoolean("preferred") == true && !path.optBoolean("expired", true)
            }
            rows.put(JSONObject().put("id", id).put("role", role).put("direct", direct)
                .put("latency", peer.optInt("latencyMs", -1).takeIf { it >= 0 } ?: JSONObject.NULL))
        }
        val snapshot = rows.toString().takeIf { installed() && observing } ?: return "stale_owner"
        peers = snapshot
        return null
    }

    private suspend fun readMoons(runtime: RustTierHostedSession, lease: HostedManagement.Ready): String? =
        readMoonsWithPayload(runtime, lease).second

    private suspend fun readMoonsWithPayload(
        runtime: RustTierHostedSession,
        lease: HostedManagement.Ready,
    ): Pair<String?, String?> {
        val result = request(runtime, lease) { runtime.readMoons(lease) }
        val reply = result.payload ?: return null to result.error
        if (!installed()) return null to "stale_owner"
        if (reply.optString("state") != "moons") return null to "backend_error"
        val entries = reply.optJSONArray("entries") ?: return null to "backend_error"
        val encoded = JSONObject().put("entries", entries).put("results", JSONObject(editResults)).toString()
        synchronized(this) {
            if (moonEvent != encoded) {
                moonEvent = encoded
                moonSequence++
            }
        }
        return encoded to null
    }

    private data class Edit(val token: String, val world: String, val remove: Boolean, val seed: String?, val name: String?)

    private fun parseEdits(args: Any?): List<Edit>? {
        val list = args as? JSONArray ?: return null
        if (list.length() > 8) return null
        return (0 until list.length()).map { index ->
            val value = list.optJSONObject(index) ?: return null
            val token = value.optString("token").takeIf(TOKEN::matches) ?: return null
            val world = value.optString("id").takeIf(WORLD::matches) ?: return null
            val remove = value.opt("remove") as? Boolean ?: return null
            val seed = value.optString("seed").takeIf(PEER::matches)
            val name = value.optString("name").takeIf { it.isNotBlank() }
            if (!value.isNull("definition") || !remove && seed == null || (name?.length ?: 0) > 64) return null
            Edit(token, world, remove, seed, name)
        }.takeIf { edits -> edits.map { it.token }.distinct().size == edits.size }
    }

    private suspend fun updateMoons(runtime: RustTierHostedSession, lease: HostedManagement.Ready, args: Any?): String {
        val edits = parseEdits(args) ?: return failure("invalid_request")
        for (edit in edits) {
            if (editResults[edit.token] == JSONObject.NULL) continue
            val result = request(runtime, lease) {
                if (edit.remove) runtime.deorbit(lease, edit.world)
                else runtime.applyMoon(lease, edit.world, edit.seed, edit.name, null)
            }
            if (!installed()) return failure("stale_owner")
            val reply = result.payload
            editResults[edit.token] = when {
                reply?.optString("state") == "applied" -> JSONObject.NULL
                result.error == "timeout" -> "timeout"
                else -> "service"
            }
            if (editResults.size > 32) editResults.remove(editResults.keys.first())
        }
        readMoons(runtime, lease)
        if (!installed()) return failure("stale_owner")
        val results = JSONObject()
        edits.forEach { edit -> editResults[edit.token]?.let { results.put(edit.token, it) } }
        return success(JSONObject().put("editResults", results))
    }

    private data class Read(val payload: JSONObject? = null, val error: String = "backend_error", val ticket: Long? = null)

    private suspend fun request(
        runtime: RustTierHostedSession, lease: HostedManagement.Ready, timeoutMs: Long = 3_000, send: () -> Long?,
    ): Read {
        if (!installed() || (runtime.management() as? HostedManagement.Ready)?.epoch != lease.epoch)
            return Read(error = "stale_owner")
        val pending = callbacks.begin(lease.epoch)
        var token: Long? = null
        var awaited: CompletableDeferred<JSONObject?>? = null
        var hasTerminal = false
        try {
            token = send() ?: return Read(error = "busy")
            val reply = callbacks.attach(pending, token) ?: return Read(error = "stale_owner")
            awaited = reply
            return withTimeoutOrNull(timeoutMs) {
                val result = reply.await() ?: return@withTimeoutOrNull Read(error = "stale_owner")
                hasTerminal = true
                if (installed() && (runtime.management() as? HostedManagement.Ready)?.epoch == lease.epoch)
                    Read(result, ticket = token) else Read(error = "stale_owner")
            } ?: Read(error = "timeout")
        } finally {
            callbacks.finish(pending, token, awaited)
            if (!hasTerminal) token?.let { runtime.cancelManagement(lease, it) }
        }
    }

    companion object {
        private val PEER = Regex("[0-9a-f]{10}")
        private val WORLD = Regex("[0-9a-f]{16}")
        private val TOKEN = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val MOON_TERMINALS = setOf(
            "unauthorized", "unsupported", "timeout", "timed-out", "cancelled", "retired", "target-changed", "busy",
            "unconfirmed", "measurement-unconfirmed", "qualification-required", "unavailable", "dns-failed", "no-receipt",
        )
        private val PROBE_TERMINALS = MOON_TERMINALS + setOf("verified", "unverified", "refused")
        val operations = listOf("ObservePeers", "RefreshPeers", "ViewMoons", "UpdateMoons")
        fun failure(code: String) = JSONObject().put("ok", false).put("error", code).toString()
        private fun success(value: Any = JSONObject.NULL) = JSONObject().put("ok", true).put("value", value).toString()

        internal fun parseMoonDurationMs(args: JSONObject): Int? {
            if (!args.has("durationMs") || args.isNull("durationMs")) return 1_000
            val raw = args.opt("durationMs")
            val ms = when (raw) {
                is Int -> raw
                is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else return null
                is Number -> {
                    val d = raw.toDouble()
                    if (d.isFinite() && d == kotlin.math.floor(d) && d in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
                        d.toInt()
                    } else {
                        return null
                    }
                }
                else -> return null
            }
            return ms.takeIf { it in 1_000..15_000 }
        }
    }
}
