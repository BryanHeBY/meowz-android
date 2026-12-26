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
import org.rusttier.android.HostedMoonAdmission
import org.rusttier.android.HostedMoonEditResult
import org.rusttier.android.HostedMoonFailure
import org.rusttier.android.HostedMoonMeasurementMode
import org.rusttier.android.HostedMoonTarget
import org.rusttier.android.HostedPrefix
import org.rusttier.android.RustTierHostedSession
import org.rusttier.android.HostedMoonTerminals
import org.rusttier.android.HostedMoonSnapshot
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicReference

// The Android picker uses whole seconds. Check before converting to milliseconds
// so an out-of-range duration can never overflow or silently shorten a measurement.
// RT validates each direction independently in PeerSpeedTestOptions.
private const val MAX_MOON_SECONDS = 10
fun hostedMoonDurationMs(seconds: Int): Int? =
    seconds.takeIf { it in 1..MAX_MOON_SECONDS }?.times(1_000)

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
    private var polling: Job? = null
    private var lastPoll = 0L
    @Volatile private var current: Installation? = null
    val ready: Boolean get() = current?.ready == true
    private val moonAuthority: MoonAuthority? get() = current?.authority
    private val moonRequest = AtomicReference<MoonRequest?>(null)

    // A parked reader can be replaced without changing the owner or even the SDK lease.
    // Retiring this object also detaches any delayed replies, edit tokens and list events.
    internal class Installation(val sequence: Long) {
        val callbacks = HostedManagementReplies<JSONObject>()
        // Dedupe within one installation only. A past receipt must never be
        // attached to the next ordinary (or unrelated edit's) list refresh.
        val submittedEdits = linkedSetOf<String>()
        @Volatile var authority: MoonAuthority? = null
        @Volatile var ready = false
        @Volatile var page: PeerPage? = null
            private set
        @Volatile var moonEvent: Pair<Long, String>? = null
            private set

        fun observePeers(visible: Boolean) {
            if (!visible) page = null else if (page == null) page = PeerPage()
        }

        fun recordMoons(encoded: String) {
            val previous = moonEvent
            if (previous?.second != encoded) moonEvent = ((previous?.first ?: 0L) + 1L) to encoded
        }
    }

    internal class PeerPage {
        @Volatile private var result = Result("loading", null)
        // Date the successful SDK read once. Polling the Binder cache must not renew it.
        private data class Result(
            val state: String,
            val rows: String?,
            val readAt: Long? = rows?.let { System.currentTimeMillis() },
        )

        fun complete(rows: String?) {
            result = when (rows) {
                null -> Result("unavailable", null)
                "[]" -> Result("empty", rows)
                else -> Result("observed", rows)
            }
        }

        fun decorate(connection: JSONObject) {
            val snapshot = result
            val peers = snapshot.rows?.let(::JSONArray) ?: JSONArray()
            // The SDK can observe claims for multiple networks. Only the single
            // currently installed profile may authorize an address in the UI.
            // Re-evaluate on every Binder read, including cached observations.
            val profile = connection.optJSONArray("profiles")?.takeIf { it.length() == 1 }?.optJSONObject(0)
            val network = if (connection.opt("hasInterface") == true && profile != null &&
                profile.opt("hasInterface") == true && profile.opt("state") == "OK"
            ) (profile.opt("id") as? String)?.takeIf { it.matches(WORLD) && it != "0000000000000000" } else null
            for (index in 0 until peers.length()) {
                val peer = peers.getJSONObject(index)
                val claims = peer.remove("networkIps") as? JSONArray ?: continue
                if (network == null) continue
                val visible = JSONArray()
                for (i in 0 until claims.length()) {
                    val claim = claims.optJSONObject(i) ?: continue
                    if (claim.opt("networkId") != network) continue
                    val address = claim.opt("address") as? String ?: continue
                    if (HostedPrefix.numericAddress(address) == null) continue
                    visible.put(JSONObject().put("networkId", network).put("address", address))
                }
                peer.put("networkIps", visible)
            }
            connection.put("peers", peers)
                .put("peersObserved", snapshot.rows != null)
                .put("hostedPeerState", snapshot.state)
                .put("hostedPeersReadAt", snapshot.readAt)
        }
    }

    private fun active(reader: Installation) = current === reader && installed()

    @Synchronized
    fun observe(available: Boolean, visible: Boolean, installation: Long?) {
        val sequence = installation?.takeIf { it > 0 && available && installed() }
        if (current?.sequence != sequence) {
            invalidateMoonDiagnostics()
            current = sequence?.let(::Installation)
        }
        val reader = current ?: return
        reader.observePeers(visible)
        val now = SystemClock.elapsedRealtime()
        if (polling?.isActive == true || now - lastPoll < 1_000L) return
        lastPoll = now
        polling = scope.launch {
            requests.withLock {
                if (!active(reader)) return@withLock
                val runtime = session()
                val lease = runtime?.management() as? HostedManagement.Ready
                if (runtime == null || lease == null || !active(reader)) {
                    reader.ready = false
                    reader.page?.complete(null)
                    reader.authority = null
                    return@withLock
                }
                reader.ready = true
                reader.page?.let { readPeers(reader, it, runtime, lease) }
                if (moonRequest.get() == null) readMoonsWithPayload(reader, runtime, lease)
                if (active(reader) && reader.authority?.epoch != lease.epoch) {
                    reader.authority = null
                    val answer = request(reader, runtime, lease) { runtime.moonDiagnostics(lease) }.payload
                    if (active(reader) && answer?.opt("kind") == "moon_diagnostics" &&
                        answer.opt("state") == "supported" && answer.opt("version") == 1
                    ) reader.authority = MoonAuthority(reader.sequence, lease.epoch,
                        phaseReceipts = answer.opt("phaseReceipts") == 1, probeReceipts = answer.opt("probeReceipts") == 1,
                        terminalReceipts = answer.opt("terminalReceipts") == 1,
                        parallelPeerRefresh = answer.opt("concurrentReads") == 1,
                        liveProgress = answer.opt("liveProgress") == 1)
                }
            }
        }
    }

    fun decorate(connection: JSONObject, available: Boolean) {
        val reader = current?.takeIf { available && active(it) }
        val page = reader?.page
        if (page != null) page.decorate(connection)
        else connection.put("peers", JSONArray()).put("peersObserved", false).put("hostedPeerState", "unavailable")
            .remove("hostedPeersReadAt")
        connection.put("hostedMoonProgress", activeProgress().takeIf { reader?.ready == true })
    }

    fun events(generation: Long): JSONArray {
        val (sequence, payload) = current?.takeIf(::active)?.moonEvent ?: return JSONArray()
        return JSONArray().put(JSONObject().put("eventSeq", sequence).put("kind", "moons")
            .put("ownerAttachment", generation).put("ownerSelectionGeneration", generation)
            .put("ownerPhysicalEpoch", generation).put("payload", JSONObject(payload)))
    }

    fun publish(encoded: String) {
        val reader = current?.takeIf(::active) ?: return
        if (encoded.length > 128 * 1024) return
        val reply = runCatching { JSONObject(encoded) }.getOrNull() ?: return
        val epoch = reply.optString("epoch").toLongOrNull() ?: return
        val token = reply.optString("token").toLongOrNull() ?: return
        reader.callbacks.publish(epoch, token, reply.optString("kind"), reply)
    }

    fun retire() {
        invalidateMoonDiagnostics()
        scope.cancel()
    }

    @Synchronized
    fun invalidateMoonDiagnostics() {
        val reader = current
        current = null
        polling?.cancel()
        polling = null
        lastPoll = 0L
        reader?.callbacks?.invalidate()
        val retired = reader?.authority
        moonRequest.getAndSet(null)?.job?.cancel()
        trackedMoon.set(null)
        if (retired?.phaseReceipts == true) {
            android.util.Log.i("MeowzHostedMoon", "client-moon-scope owner=$ownerGeneration" +
                " installation=${retired.installation} epoch=${retired.epoch} state=retired")
        }
    }

    fun supportsMoonDiagnostics(installation: Long): Boolean =
        installed() && moonAuthority?.installation == installation

    suspend fun command(op: String, args: Any?, installation: Long, network: String): String {
        val reader = current?.takeIf { it.sequence == installation && active(it) } ?: return failure("stale_owner")
        val page = reader.page
        return withContext(Dispatchers.IO) {
            if (!active(reader)) return@withContext failure("stale_owner")
            when (op) {
                "refreshPeers" -> if (moonRequest.get() != null && reader.authority?.parallelPeerRefresh != true)
                    failure("busy")
                else withTimeoutOrNull(12_000L) { dispatch(reader, page, op, args) } ?: failure("timeout")
                "runHostedMoonDiagnostic" -> runMoonDiagnostic(args, installation, network)
                "cancelHostedMoonDiagnostic" -> cancelMoonDiagnostic(args, installation)
                else -> dispatch(reader, page, op, args)
            }
        }
    }

    internal data class MoonAuthority(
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

    private suspend fun dispatch(reader: Installation, page: PeerPage?, op: String, args: Any?): String = requests.withLock {
        val runtime = session()?.takeIf { active(reader) } ?: return@withLock failure("stale_owner")
        val lease = runtime.management() as? HostedManagement.Ready ?: run {
            if (op == "refreshPeers") page?.complete(null)
            return@withLock failure("missing_owner")
        }
        when (op) {
            "refreshPeers" -> {
                val id = (args as? JSONObject)?.opt("requestId") as? String
                if (id == null || !TOKEN.matches(id)) return@withLock failure("invalid_request")
                if (page == null || reader.page !== page) return@withLock failure("stale_owner")
                val failed = readPeers(reader, page, runtime, lease)
                if (failed != null) failure(failed)
                else if (reader.page !== page || !active(reader)) failure("stale_owner")
                else success(JSONObject().put("requestId", id))
            }
            "viewMoons" -> if (moonRequest.get() != null) failure("busy")
                else {
                    val (encoded, err) = readMoonsWithPayload(reader, runtime, lease)
                    if (encoded == null) failure(err ?: "backend_error")
                    else success(JSONObject(encoded))
                }
            "updateMoons" -> if (moonRequest.get() != null) failure("busy")
                else updateMoons(reader, runtime, lease, args)
            else -> failure("unsupported")
        }
    }

    private suspend fun readPeers(
        reader: Installation, page: PeerPage, runtime: RustTierHostedSession, lease: HostedManagement.Ready,
    ): String? {
        if (reader.page !== page) return "stale_owner"
        var rows: String? = null
        try {
            val result = request(reader, runtime, lease) { runtime.observePeers(lease) }
            if (reader.page !== page || !active(reader)) return "stale_owner"
            val reply = result.payload ?: return result.error
            rows = peerRows(reply) ?: return "backend_error"
            return null
        } finally {
            // Keep failure distinct from a genuine empty list, even on timeout or malformed data.
            page.complete(rows)
        }
    }

    private suspend fun readMoonsWithPayload(
        reader: Installation, runtime: RustTierHostedSession, lease: HostedManagement.Ready,
    ): Pair<String?, String?> {
        val result = moonCommand(reader, runtime, lease) { runtime.submitReadMoons(lease) }
        if (!active(reader)) return null to "stale_owner"
        if (result is HostedMoonEditResult.Failed) return null to result.reason.code
        if (result !is HostedMoonEditResult.Readback) return null to "unconfirmed"
        val encoded = moonListPayload(result.entriesJson).toString()
        reader.recordMoons(encoded)
        return if (active(reader)) encoded to null else null to "stale_owner"
    }

    internal data class Edit(
        val token: String, val world: String, val remove: Boolean, val seed: String?,
        val name: String?, val definition: String?,
    )

    private suspend fun updateMoons(
        reader: Installation, runtime: RustTierHostedSession, lease: HostedManagement.Ready, args: Any?,
    ): String {
        val edits = parseEdits(args) { RustTierHostedSession.inspectMoon(it) } ?: return failure("invalid_request")
        val results = JSONObject()
        for (edit in edits) {
            if (!active(reader)) return failure("stale_owner")
            if (!reader.submittedEdits.add(edit.token)) {
                results.put(edit.token, "unconfirmed")
                continue
            }
            if (reader.submittedEdits.size > 32) reader.submittedEdits.remove(reader.submittedEdits.first())
            val result = moonCommand(reader, runtime, lease) {
                if (edit.remove) runtime.submitDeorbit(lease, edit.world)
                else runtime.submitApplyMoon(lease, edit.world, edit.seed, edit.name, edit.definition)
            }
            results.put(edit.token, when (result) {
                HostedMoonEditResult.Applied -> JSONObject.NULL
                is HostedMoonEditResult.Failed -> result.reason.code
                else -> "unconfirmed"
            })
        }
        // The read has its own SDK ticket and must use the original lease.
        // Never turn a missing list into [] (which would confirm a removal).
        val (snapshot, error) = readMoonsWithPayload(reader, runtime, lease)
        if (!active(reader)) return failure("stale_owner")
        if (snapshot == null) edits.forEach { edit ->
            if (results.isNull(edit.token)) results.put(edit.token, error ?: "unconfirmed")
        }
        return success((snapshot?.let { JSONObject(it) } ?: JSONObject()).put("results", results))
    }

    private suspend fun moonCommand(
        reader: Installation, runtime: RustTierHostedSession, lease: HostedManagement.Ready,
        submit: () -> HostedMoonAdmission,
    ): HostedMoonEditResult {
        var admission: HostedMoonAdmission? = null
        var terminal: HostedMoonEditResult? = null
        val read = request(reader, runtime, lease, accepts = { reply ->
            // The SDK validates the scope, ticket, operation and world. Both
            // early and asynchronous replies pass through this same gate.
            val accepted = admission as? HostedMoonAdmission.Accepted
            terminal = accepted?.terminal(lease, reply.toString())
            terminal != null
        }) {
            admission = submit()
            (admission as? HostedMoonAdmission.Accepted)?.token
        }
        if (read.payload != null) terminal?.let { return it }
        val reason = (admission as? HostedMoonAdmission.Refused)?.reason ?: when (read.error) {
            "timeout" -> HostedMoonFailure.Timeout
            "stale_owner" -> HostedMoonFailure.Revoked
            else -> HostedMoonFailure.Unconfirmed
        }
        return HostedMoonEditResult.Failed(reason)
    }

    private data class Read(val payload: JSONObject? = null, val error: String = "backend_error", val ticket: Long? = null)

    private suspend fun request(
        reader: Installation, runtime: RustTierHostedSession, lease: HostedManagement.Ready,
        timeoutMs: Long = 3_000, accepts: (JSONObject) -> Boolean = { true }, send: () -> Long?,
    ): Read {
        fun validLease() = active(reader) && session() === runtime &&
            (runtime.management() as? HostedManagement.Ready)?.epoch == lease.epoch
        if (!validLease()) return Read(error = "stale_owner")
        val callbacks = reader.callbacks
        val pending = callbacks.begin(lease.epoch)
        var token: Long? = null
        var awaited: CompletableDeferred<JSONObject?>? = null
        var hasTerminal = false
        try {
            // Serialize only SDK enqueue with retirement, never the callback wait.
            val ticket = synchronized(this) {
                if (!active(reader)) return Read(error = "stale_owner")
                send()
            } ?: return Read(error = "busy")
            token = ticket
            if (!active(reader)) return Read(error = "stale_owner")
            val reply = callbacks.attach(pending, ticket, accepts) ?: return Read(error = "stale_owner")
            awaited = reply
            return withTimeoutOrNull(timeoutMs) {
                val result = reply.await() ?: return@withTimeoutOrNull Read(error = "stale_owner")
                hasTerminal = true
                if (validLease()) Read(result, ticket = ticket) else Read(error = "stale_owner")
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

        internal fun matchesInstallation(command: JSONObject, diagnostic: Boolean, sequence: Long): Boolean {
            val envelope = if (diagnostic) command.optJSONObject("args") ?: return false else command
            val expected = when (val number = envelope.opt("ownerInstallationSequence")) {
                is Int -> number.toLong()
                is Long -> number
                else -> return false
            }
            return sequence > 0 && expected == sequence
        }

        internal fun moonListPayload(entries: String) =
            JSONObject().put("entries", JSONArray(entries)).put("results", JSONObject())

        internal fun parseEdits(args: Any?, inspect: (ByteArray) -> String?): List<Edit>? {
            val list = args as? JSONArray ?: return null
            if (list.length() !in 1..8) return null
            return (0 until list.length()).map { index ->
                val value = list.optJSONObject(index) ?: return null
                val token = (value.opt("token") as? String)?.takeIf(TOKEN::matches) ?: return null
                val world = (value.opt("id") as? String)?.takeIf(WORLD::matches) ?: return null
                val remove = value.opt("remove") as? Boolean ?: return null
                val seed = if (value.isNull("seed")) null
                    else (value.opt("seed") as? String)?.takeIf(PEER::matches) ?: return null
                val name = if (value.isNull("name")) null else value.opt("name") as? String ?: return null
                if ((name?.length ?: 0) > 64) return null
                val definition = if (value.isNull("definition")) null else {
                    val hex = value.opt("definition") as? String ?: return null
                    // Same file size limit as the SDK picker. Inspect the original
                    // bytes again at the process boundary, never a guessed seed.
                    if (remove || seed != null || hex.length !in 2..32_766 || hex.length % 2 != 0 ||
                        hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }
                    ) return null
                    val bytes = ByteArray(hex.length / 2) { i ->
                        ((hex[2 * i].digitToInt(16) shl 4) or hex[2 * i + 1].digitToInt(16)).toByte()
                    }
                    if (inspect(bytes) != world) return null
                    hex
                }
                if (!remove && definition == null && seed == null) return null
                Edit(token, world, remove, seed, name, definition)
            }.takeIf { edits -> edits.map { it.token }.distinct().size == edits.size }
        }

        internal fun peerRows(reply: JSONObject): String? {
            val state = reply.optString("state")
            if (state != "observed" && state != "empty") return null
            val observed = reply.optJSONArray("peers") ?: return null
            if ((state == "empty") != (observed.length() == 0)) return null
            val rows = JSONArray()
            for (index in 0 until observed.length()) {
                val peer = observed.optJSONObject(index) ?: return null
                val id = (peer.opt("id") as? String)?.takeIf(PEER::matches) ?: return null
                val name = (peer.opt("name") as? String)?.takeIf {
                    it.isNotBlank() && it.encodeToByteArray().size <= 128 && it.none { c ->
                        c.isISOControl() || c in '\u2028'..'\u202e' || c in '\u2066'..'\u2069'
                    }
                }
                val role = peer.optString("role").takeIf { it in setOf("Leaf", "Moon", "Planet") } ?: return null
                val paths = peer.optJSONArray("paths") ?: return null
                val direct = (0 until paths.length()).any {
                    val path = paths.optJSONObject(it)
                    path?.optBoolean("preferred") == true && !path.optBoolean("expired", true)
                }
                rows.put(JSONObject().put("id", id).put("role", role).put("direct", direct)
                    .put("name", name).put("networkIps", peer.optJSONArray("networkIps"))
                    .put("latency", peer.optInt("latencyMs", -1).takeIf { it >= 0 } ?: JSONObject.NULL))
            }
            return rows.toString()
        }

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
            return ms.takeIf { it in 1_000..(MAX_MOON_SECONDS * 1_000) }
        }
    }
}
