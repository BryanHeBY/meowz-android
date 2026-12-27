package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.aidl.TrafficStats
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.awaitBody
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.logbook.LogbookLevel
import io.github.bryanheby.meowz.android.logbook.LogbookPage
import io.github.bryanheby.meowz.android.net.IpGeo
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.ConfigurationOverrideCodec
import io.github.bryanheby.meowz.android.preference.OverrideSection
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import java.io.IOException
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

open class KsuHttpException(
    val code: Int,
    val errorKind: String,
    val errorCode: String?,
    override val message: String,
) : IOException(message)

class KsuRevisionConflictException(
    message: String,
    errorCode: String? = null,
) : KsuHttpException(409, "revision_conflict", errorCode, message)

class KsuManageDisabledException(
    message: String,
    errorCode: String? = null,
) : KsuHttpException(403, "manage_disabled", errorCode, message)

val KsuJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

/**
 * Classifies transport/auth exceptions into user-actionable [KsuConnectionStatus] states.
 */
fun classifyKsuFailure(throwable: Throwable, socketPath: String): KsuConnectionStatus {
    val chain = generateSequence(throwable) { it.cause }.toList()
    val auth = chain.filterIsInstance<KsuPeerAuthException>().firstOrNull()
    if (auth != null) return KsuConnectionStatus.PeerAuthFailed(auth.message ?: "Unexpected daemon UID")

    val chainText = chain.mapNotNull { it.message }.joinToString(" | ").lowercase()
    val fallbackMessage = throwable.message?.takeIf(String::isNotBlank) ?: throwable::class.java.simpleName

    if (chain.any { it is UnknownServiceException } ||
        "cleartext" in chainText ||
        "network security policy" in chainText
    ) {
        return KsuConnectionStatus.CleartextBlocked(fallbackMessage)
    }

    if (chain.any { it is KsuHttpException } ||
        "unreadable daemon response" in chainText ||
        "daemon ping rejected" in chainText
    ) {
        return KsuConnectionStatus.DaemonError(fallbackMessage)
    }

    return when {
        "enoent" in chainText || "no such file or directory" in chainText ->
            KsuConnectionStatus.SocketMissing(socketPath)
        "eacces" in chainText || "eperm" in chainText || "permission denied" in chainText ->
            KsuConnectionStatus.PermissionDenied(socketPath)
        else -> KsuConnectionStatus.Unavailable(fallbackMessage)
    }
}

/**
 * HTTP/1.1 + WebSocket client for `/ksu/` endpoints on the single KernelSU
 * daemon Unix socket (and `MockWebServer` in unit tests).
 */
class KsuDaemonClient(
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL,
    private val clientProvider: () -> OkHttpClient,
    private val json: Json = KsuJson,
) {
    private val emptyJsonBody = "{}".toRequestBody(JSON_MEDIA)

    private fun url(vararg segments: String): HttpUrl.Builder =
        baseUrl.newBuilder().apply {
            segments.forEach(::addPathSegment)
        }

    private fun standardClient(): OkHttpClient = clientProvider()

    private fun longTimeoutClient(readTimeoutSeconds: Long): OkHttpClient =
        clientProvider().newBuilder()
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .build()

    // -------------------------------------------------------------------------
    // Health & runtime lifecycle
    // -------------------------------------------------------------------------

    // Timeout-specific clients share their socket binding's connection pool.
    // A different socket path must not inherit this daemon's incompatible version.
    // The pool identifies a socket binding, not an individual probe. A new
    // ping replaces the slot before doing I/O. Only that exact slot can
    // publish its result, including the automatic check before a first write.
    private class Protocol(val pool: okhttp3.ConnectionPool, val compatible: Boolean?)
    private val protocolLock = Any()
    private var protocol: Protocol? = null

    private fun beginPingLocked(client: OkHttpClient): Protocol {
        val pool = client.connectionPool
        if (pool !== standardClient().connectionPool) throw IOException("stale_connection")
        // Keep an explicit rejection until a newer valid reply replaces it.
        // Never carry a prior grant across a failed or cancelled probe.
        val rejected = protocol?.let { it.pool === pool && it.compatible == false } == true
        return Protocol(pool, if (rejected) false else null).also { protocol = it }
    }

    // The tile can be the first caller in a fresh process. Verify before its first mutation,
    // using the exact peer-checked client that will write, including timeout-specific clones.
    private fun checkProtocol(client: OkHttpClient, request: Request) {
        if (request.url.encodedPath == "/ksu/ping") return
        val probe = synchronized(protocolLock) {
            val known = protocol?.takeIf { it.pool === client.connectionPool }
            if (known?.compatible == false) throw unsupportedProtocol()
            if (request.method == "GET" || baseUrl != DEFAULT_BASE_URL) return
            if (known?.compatible == true) null else beginPingLocked(client)
        }
        if (probe != null) {
            val ping = Request.Builder().url(url("ksu", "ping").build()).build()
            client.newCall(ping).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw toHttpException(response.code, body)
                recordProtocol(probe, decode(KsuPingResponse.serializer(), body))
            }
        }
        synchronized(protocolLock) {
            val current = protocol
            if (client.connectionPool !== standardClient().connectionPool ||
                current?.pool !== client.connectionPool || current.compatible != true
            ) throw IOException("stale_connection")
        }
    }

    private fun unsupportedProtocol() = KsuHttpException(
        code = 200, errorKind = "unsupported_protocol", errorCode = "unsupported_protocol",
        message = "Unsupported daemon protocol",
    )

    suspend fun ping(): KsuPingResponse {
        val client = standardClient()
        val probe = synchronized(protocolLock) { beginPingLocked(client) }
        val resp = execute(Request.Builder().url(url("ksu", "ping").build()).build(), client) {
            decode(KsuPingResponse.serializer(), it)
        }
        return recordProtocol(probe, resp)
    }

    private fun recordProtocol(probe: Protocol, resp: KsuPingResponse): KsuPingResponse {
        if (!resp.ok || resp.pid <= 0 || resp.daemonVersion.isBlank()) {
            throw KsuHttpException(
                code = 200,
                errorKind = "invalid_ping",
                errorCode = "invalid_ping",
                message = "Daemon ping rejected: ok=${resp.ok}, pid=${resp.pid}, version='${resp.daemonVersion}'",
            )
        }
        synchronized(protocolLock) {
            if (protocol !== probe || probe.pool !== standardClient().connectionPool) {
                throw IOException("stale_connection")
            }
            protocol = Protocol(probe.pool, resp.protocolVersion == 1)
        }
        if (resp.protocolVersion != 1) throw unsupportedProtocol()
        return resp
    }

    suspend fun status(): KsuStatusResponse =
        get("/ksu/status", KsuStatusResponse.serializer())

    suspend fun startRuntime(profileId: Long? = null): KsuStatusResponse =
        postJson(
            url("ksu", "runtime", "start").build(),
            json.encodeToString(KsuStartRuntimeRequest.serializer(), KsuStartRuntimeRequest(profileId)),
            KsuStatusResponse.serializer(),
            client = longTimeoutClient(30),
        )

    suspend fun stopRuntime(): KsuStatusResponse =
        postEmpty(
            url("ksu", "runtime", "stop").build(),
            KsuStatusResponse.serializer(),
            client = longTimeoutClient(30),
        )

    suspend fun restartRuntime(): KsuStatusResponse =
        postEmpty(
            url("ksu", "runtime", "restart").build(),
            KsuStatusResponse.serializer(),
            client = longTimeoutClient(45),
        )

    suspend fun reloadRuntime(): KsuStatusResponse =
        postEmpty(
            url("ksu", "runtime", "reload").build(),
            KsuStatusResponse.serializer(),
            client = longTimeoutClient(30),
        )

    suspend fun patchSettings(patch: KsuSettingsPatch): KsuStatusResponse =
        sendJson(
            method = "PATCH",
            target = url("ksu", "settings").build(),
            body = json.encodeToString(KsuSettingsPatch.serializer(), patch),
            serializer = KsuStatusResponse.serializer(),
            client = longTimeoutClient(30),
        )

    // -------------------------------------------------------------------------
    // Profiles & subscriptions
    // -------------------------------------------------------------------------

    suspend fun listProfiles(): List<KsuProfileDto> =
        get("/ksu/profiles", KsuProfilesResponse.serializer()).profiles

    suspend fun getProfile(id: Long): KsuProfileDto? =
        try {
            execute(Request.Builder().url(url("ksu", "profiles", id.toString()).build()).build()) { body ->
                decode(KsuProfileDto.serializer(), body)
            }
        } catch (e: KsuHttpException) {
            if (e.code == 404) null else throw e
        }

    suspend fun addSubscription(
        name: String,
        urlStr: String,
        autoUpdate: Boolean = true,
        updateIntervalHours: Int = 24,
    ): KsuProfileDto = postJson(
        url("ksu", "profiles", "subscription").build(),
        json.encodeToString(
            KsuAddSubscriptionRequest.serializer(),
            KsuAddSubscriptionRequest(name, urlStr, autoUpdate, updateIntervalHours),
        ),
        KsuProfileDto.serializer(),
        client = longTimeoutClient(90),
    )

    suspend fun addLocal(name: String, yamlContent: String): KsuProfileDto = postJson(
        url("ksu", "profiles", "local").build(),
        json.encodeToString(KsuAddLocalRequest.serializer(), KsuAddLocalRequest(name, yamlContent)),
        KsuProfileDto.serializer(),
        client = longTimeoutClient(30),
    )

    suspend fun updateProfile(id: Long, name: String, urlStr: String): KsuProfileDto = sendJson(
        method = "PUT",
        target = url("ksu", "profiles", id.toString()).build(),
        body = json.encodeToString(KsuUpdateProfileRequest.serializer(), KsuUpdateProfileRequest(name, urlStr)),
        serializer = KsuProfileDto.serializer(),
        client = longTimeoutClient(90),
    )

    suspend fun setAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int): KsuProfileDto = sendJson(
        method = "PATCH",
        target = url("ksu", "profiles", id.toString(), "auto-update").build(),
        body = json.encodeToString(KsuAutoUpdateRequest.serializer(), KsuAutoUpdateRequest(enabled, intervalHours)),
        serializer = KsuProfileDto.serializer(),
    )

    suspend fun selectProfile(id: Long): KsuStatusResponse = postEmpty(
        url("ksu", "profiles", id.toString(), "select").build(),
        KsuStatusResponse.serializer(),
        client = longTimeoutClient(30),
    )

    suspend fun duplicateProfile(id: Long, name: String): KsuProfileDto? =
        try {
            postJson(
                url("ksu", "profiles", id.toString(), "duplicate").build(),
                json.encodeToString(KsuDuplicateRequest.serializer(), KsuDuplicateRequest(name)),
                KsuProfileDto.serializer(),
            )
        } catch (e: KsuHttpException) {
            if (e.code == 404) null else throw e
        }

    suspend fun refreshProfile(id: Long, onlyIfUnedited: Boolean = false): KsuRefreshResponse = postJson(
        url("ksu", "profiles", id.toString(), "refresh").build(),
        json.encodeToString(KsuRefreshRequest.serializer(), KsuRefreshRequest(onlyIfUnedited)),
        KsuRefreshResponse.serializer(),
        client = longTimeoutClient(90),
    )

    suspend fun updateYaml(expected: ProfileRecord, yamlContent: String): KsuProfileDto = sendJson(
        method = "PUT",
        target = url("ksu", "profiles", expected.id.toString(), "yaml").build(),
        body = json.encodeToString(KsuUpdateYamlRequest.serializer(), KsuUpdateYamlRequest(
            yamlContent, expected.yamlContent, expected.url, expected.lastUpdated,
        )),
        serializer = KsuProfileDto.serializer(),
        client = longTimeoutClient(30),
    )

    suspend fun revertYaml(expected: ProfileRecord): KsuProfileDto = postJson(
        url("ksu", "profiles", expected.id.toString(), "revert-yaml").build(),
        json.encodeToString(KsuRevertYamlRequest.serializer(), KsuRevertYamlRequest(
            expected.yamlContent, expected.url, expected.lastUpdated,
        )),
        KsuProfileDto.serializer(),
        client = longTimeoutClient(30),
    )

    suspend fun saveSelectedProxy(id: Long, proxyName: String): KsuOkResponse = sendJson(
        method = "PUT",
        target = url("ksu", "profiles", id.toString(), "selected-proxy").build(),
        body = json.encodeToString(KsuSelectedProxyRequest.serializer(), KsuSelectedProxyRequest(proxyName)),
        serializer = KsuOkResponse.serializer(),
    )

    suspend fun deleteProfile(id: Long): KsuOkResponse = execute(
        Request.Builder().url(url("ksu", "profiles", id.toString()).build()).delete().build(),
    ) { body -> decode(KsuOkResponse.serializer(), body) }

    // -------------------------------------------------------------------------
    // Validation, overrides, DNS & GeoX
    // -------------------------------------------------------------------------

    suspend fun validateConfig(
        yaml: String,
        dnsSettingsJson: String,
        dnsWireOverrideJson: String,
    ): String? = postJson(
        url("ksu", "config", "validate").build(),
        json.encodeToString(
            KsuValidateConfigRequest.serializer(),
            KsuValidateConfigRequest(yaml, dnsSettingsJson, dnsWireOverrideJson),
        ),
        KsuValidationResponse.serializer(),
        client = longTimeoutClient(30),
    ).error

    suspend fun validateProfileStructure(yaml: String): String? = postJson(
        url("ksu", "config", "validate-structure").build(),
        json.encodeToString(KsuYamlRequest.serializer(), KsuYamlRequest(yaml)),
        KsuValidationResponse.serializer(),
        client = longTimeoutClient(30),
    ).error

    suspend fun previewProfileOverrides(yaml: String): String? = postJson(
        url("ksu", "config", "preview-overrides").build(),
        json.encodeToString(KsuYamlRequest.serializer(), KsuYamlRequest(yaml)),
        KsuJsonPayloadResponse.serializer(),
    ).json

    suspend fun loadOverride(profileId: Long?): ConfigurationOverride {
        val target = if (profileId == null) {
            url("ksu", "overrides", "global").build()
        } else {
            url("ksu", "overrides", "profiles", profileId.toString()).build()
        }
        val payload = execute(Request.Builder().url(target).build()) { body ->
            decode(KsuJsonPayloadResponse.serializer(), body)
        }.json
        return if (payload.isNullOrBlank()) ConfigurationOverride() else ConfigurationOverrideCodec.decode(payload)
    }

    suspend fun saveOverrideSection(
        profileId: Long?,
        section: OverrideSection,
        expected: ConfigurationOverride,
        candidate: ConfigurationOverride,
    ): ConfigurationOverride {
        val target = if (profileId == null) {
            url("ksu", "overrides", "global", "section").build()
        } else {
            url("ksu", "overrides", "profiles", profileId.toString(), "section").build()
        }
        val payload = sendJson(
            method = "PUT",
            target = target,
            body = json.encodeToString(
                KsuOverrideSectionRequest.serializer(),
                KsuOverrideSectionRequest(
                    section = section.name,
                    expectedJson = ConfigurationOverrideCodec.encode(expected),
                    candidateJson = ConfigurationOverrideCodec.encode(candidate),
                ),
            ),
            serializer = KsuJsonPayloadResponse.serializer(),
        ).json
        return if (payload.isNullOrBlank()) ConfigurationOverride() else ConfigurationOverrideCodec.decode(payload)
    }

    suspend fun loadDns(): KsuDnsSavedResponse =
        get("/ksu/dns/settings", KsuDnsSavedResponse.serializer())

    suspend fun applyDns(settingsJson: String, selectedProfileId: Long, expectedRunId: String): String? = postJson(
        url("ksu", "dns", "apply").build(),
        json.encodeToString(
            KsuDnsApplyRequest.serializer(),
            KsuDnsApplyRequest(settingsJson, selectedProfileId, expectedRunId),
        ),
        KsuDnsApplyResponse.serializer(),
        client = longTimeoutClient(30),
    ).let { response ->
        response.issue ?: when (response.outcome) {
            null, "applied" -> null
            "saved" -> if (expectedRunId.isEmpty()) null else "PROFILE_CHANGED"
            else -> "SAVE_FAILED"
        }
    }

    suspend fun dnsStatus(): String? =
        get("/ksu/dns/status", KsuDnsStatusResponse.serializer()).statusJson

    suspend fun isFallbackGeoIpAvailable(): Boolean =
        get("/ksu/geox/fallback-country", KsuFallbackGeoIpResponse.serializer()).available

    suspend fun lookupIpGeo(ip: String): IpGeo = execute(
        Request.Builder().url(url("ksu", "geox", "lookup").addQueryParameter("ip", ip).build()).build(),
    ) { body -> decode(IpGeo.serializer(), body) }

    // -------------------------------------------------------------------------
    // Probes, history & diagnostics
    // -------------------------------------------------------------------------

    fun runProbeBlocking(id: Long, proxy: String, kind: String, arg: String): String {
        val req = Request.Builder()
            .url(url("ksu", "probes").build())
            .post(
                json.encodeToString(
                    KsuProbeRequest.serializer(),
                    KsuProbeRequest(id, proxy, kind, arg),
                ).toRequestBody(JSON_MEDIA),
            )
            .build()
        val client = longTimeoutClient(90)
        checkProtocol(client, req)
        return client.newCall(req).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw toHttpException(response.code, body)
            body
        }
    }

    fun cancelProbeBlocking(id: Long) {
        val req = Request.Builder()
            .url(url("ksu", "probes", id.toString()).build())
            .delete()
            .build()
        runCatching {
            val client = standardClient()
            checkProtocol(client, req)
            client.newCall(req).execute().close()
        }
    }

    suspend fun readLogbook(
        before: Long = 0,
        since: Long = 0,
        limit: Int = 0,
        level: LogbookLevel? = null,
        kind: String? = null,
    ): LogbookPage {
        val builder = url("ksu", "logbook")
        if (before > 0) builder.addQueryParameter("before", before.toString())
        if (since > 0) builder.addQueryParameter("since", since.toString())
        if (limit > 0) builder.addQueryParameter("limit", limit.toString())
        level?.let { builder.addQueryParameter("level", it.wire) }
        kind?.takeIf { it.isNotEmpty() }?.let { builder.addQueryParameter("kind", it) }
        val page = execute(Request.Builder().url(builder.build()).build()) { body ->
            decode(LogbookPage.serializer(), body)
        }
        page.error?.let { throw IOException(it) }
        return page
    }

    suspend fun readTrafficLedger(
        from: String,
        to: String,
        by: TrafficGroup,
        host: String? = null,
        app: String? = null,
        policy: String? = null,
        network: String? = null,
        order: TrafficOrder = TrafficOrder(),
        limit: Int? = null,
        offset: Int = 0,
    ): TrafficReport {
        val builder = url("ksu", "traffic", "ledger")
            .addQueryParameter("from", from)
            .addQueryParameter("to", to)
            .addQueryParameter("by", by.wire)
            .addQueryParameter("sort", order.sort.wire)
            .addQueryParameter("order", order.direction)
            .addQueryParameter("offset", offset.toString())
        limit?.let { builder.addQueryParameter("limit", it.toString()) }
        host?.let { builder.addQueryParameter("host", it) }
        app?.let { builder.addQueryParameter("app", it) }
        policy?.let { builder.addQueryParameter("policy", it) }
        network?.let { builder.addQueryParameter("interface", it) }
        val report = execute(Request.Builder().url(builder.build()).build()) { body ->
            decode(TrafficReport.serializer(), body)
        }
        report.error?.let { throw IOException(it) }
        return report.ordered(order, limit, offset)
    }

    suspend fun clearTrafficLedger(): Boolean = execute(
        Request.Builder().url(url("ksu", "traffic", "ledger").build()).delete().build(),
    ) { body -> decode(KsuOkResponse.serializer(), body).ok }

    suspend fun readDailyTraffic(): KsuDailyTrafficResponse =
        get("/ksu/traffic/daily", KsuDailyTrafficResponse.serializer())

    suspend fun readDiagnostics(): KsuDiagnosticsResponse =
        get("/ksu/diagnostics", KsuDiagnosticsResponse.serializer())

    suspend fun clearDiagnostics(): KsuOkResponse = execute(
        Request.Builder().url(url("ksu", "diagnostics").build()).delete().build(),
    ) { body -> decode(KsuOkResponse.serializer(), body) }

    /** Opens `/traffic` WebSocket on the same Unix socket for live bandwidth samples. */
    fun observeTrafficWebSocket(): Flow<TrafficStats> = callbackFlow {
        val wsUrl = url("traffic").build()
        val request = Request.Builder().url(wsUrl).build()
        val socket = standardClient().newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    parseTrafficFrame(text, json)?.let(::trySend)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    close(t)
                }
            },
        )
        awaitClose {
            if (!socket.close(1000, null)) {
                socket.cancel()
            }
        }
    }

    // -------------------------------------------------------------------------
    // HTTP helpers
    // -------------------------------------------------------------------------

    private suspend fun <T> get(path: String, serializer: KSerializer<T>): T {
        val trimmed = path.trimStart('/')
        val builder = baseUrl.newBuilder()
        if (trimmed.isNotEmpty()) trimmed.split('/').forEach(builder::addPathSegment)
        return execute(Request.Builder().url(builder.build()).build()) { body ->
            decode(serializer, body)
        }
    }

    private suspend fun <T> postEmpty(
        target: HttpUrl,
        serializer: KSerializer<T>,
        client: OkHttpClient = standardClient(),
    ): T = execute(
        Request.Builder().url(target).post(emptyJsonBody).build(),
        client = client,
    ) { body -> decode(serializer, body) }

    private suspend fun <T> postJson(
        target: HttpUrl,
        body: String,
        serializer: KSerializer<T>,
        client: OkHttpClient = standardClient(),
    ): T = sendJson("POST", target, body, serializer, client)

    private suspend fun <T> sendJson(
        method: String,
        target: HttpUrl,
        body: String,
        serializer: KSerializer<T>,
        client: OkHttpClient = standardClient(),
    ): T = execute(
        Request.Builder().url(target).method(method, body.toRequestBody(JSON_MEDIA)).build(),
        client = client,
    ) { text -> decode(serializer, text) }

    private suspend fun <T> execute(
        request: Request,
        client: OkHttpClient = standardClient(),
        parse: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        checkProtocol(client, request)
        val responseText = client.newCall(request).awaitBody { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw toHttpException(response.code, text)
            text
        }
        parse(responseText)
    }

    private fun <T> decode(serializer: KSerializer<T>, raw: String): T = try {
        json.decodeFromString(serializer, raw)
    } catch (_: IllegalArgumentException) {
        // Kotlin serialization can include response fragments (including profile YAML).
        throw IOException("Unreadable daemon response")
    }

    private fun toHttpException(code: Int, rawBody: String): KsuHttpException {
        val parsed = runCatching {
            json.decodeFromString(KsuErrorBody.serializer(), rawBody)
        }.getOrNull()
        // Older daemons can echo a subscription URL or even raw response data.
        // Preserve machine-readable results while exposing only bounded safe text.
        val identifier = Regex("[a-z0-9_]{1,64}")
        val kind = parsed?.error?.takeIf(identifier::matches) ?: "http_$code"
        val detail = parsed?.code?.takeIf(identifier::matches)
        val message = when (kind) {
            "revision_conflict" -> "Revision mismatch"
            "manage_disabled" -> "Read-only daemon"
            "port_in_use" -> parsed?.message?.takeIf { Regex("Port [0-9]{1,5} in use").matches(it) } ?: "Port in use"
            else -> "HTTP $code ($kind)"
        }
        return when {
            code == 409 && kind == "revision_conflict" -> KsuRevisionConflictException(message, detail)
            code == 403 && kind == "manage_disabled" -> KsuManageDisabledException(message, detail)
            else -> KsuHttpException(code, kind, detail, message)
        }
    }

    companion object {
        val DEFAULT_BASE_URL: HttpUrl = MeowzAndroidApi.UNIX_BASE_URL_STRING.toHttpUrl()
        private val JSON_MEDIA = "application/json".toMediaType()

        internal fun parseTrafficFrame(text: String, json: Json): TrafficStats? = runCatching {
            val obj: JsonObject = json.parseToJsonElement(text).jsonObject
            TrafficStats(
                txRate = obj["up"]?.jsonPrimitive?.longOrNull ?: 0L,
                rxRate = obj["down"]?.jsonPrimitive?.longOrNull ?: 0L,
                txTotal = obj["upTotal"]?.jsonPrimitive?.longOrNull ?: 0L,
                rxTotal = obj["downTotal"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.getOrNull()
    }
}
