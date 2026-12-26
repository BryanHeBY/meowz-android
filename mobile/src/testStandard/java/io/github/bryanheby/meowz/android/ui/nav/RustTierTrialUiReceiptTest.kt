package io.github.bryanheby.meowz.android.ui.nav

import org.junit.Test
import kotlinx.serialization.json.*

private val pin = RustTierTrialUiReceipt.expectedSdk
private val platformHostedOperations = setOf(
    HostedUiOperation.ObservePeers,
    HostedUiOperation.RefreshPeers,
    HostedUiOperation.ViewMoons,
    HostedUiOperation.UpdateMoons,
)
private fun owner(attachment: Int = 19, selection: Int = 5, epoch: Int = 7) = buildJsonObject {
    put("ownerAttachment", attachment)
    put("ownerSelectionGeneration", selection)
    put("ownerPhysicalEpoch", epoch)
}
private fun event(attachment: Int = 19, selection: Int = 5, epoch: Int = 7, seq: Int = 1) =
    JsonObject(owner(attachment, selection, epoch) + mapOf(
        "eventSeq" to JsonPrimitive(seq),
        "kind" to JsonPrimitive("peerSpeed"),
        "payload" to buildJsonObject { put("kind", "support"); put("token", "lab-event") },
    ))
private fun receipt() = JsonObject(owner() + buildJsonObject {
    put("backend", "rusttier-one")
    put("sdkVersion", "0.1.0")
    put("sdkSource", pin.revision)
    put("sdkSourceArchiveSha256", pin.sourceArchiveSha256)
    put("verifiedCurrentPrivateScope", true)
    put("fullNativeDiagnosticsEnabled", false)
    put("controllerScopeReady", false)
    put("supportedOperations", JsonArray(platformHostedOperations.map { JsonPrimitive(it.name) }))
    put("connection", buildJsonObject {
        put("nodeId", "0011223344")
        put("profiles", buildJsonArray {
            add(buildJsonObject { put("state", "REQUESTING_CONFIGURATION") })
        })
        put("peers", buildJsonArray {})
    })
    put("events", JsonArray(listOf(event(), event(attachment = 18), event(selection = 4), event(epoch = 6))))
})
private fun JsonObject.change(key: String, replacement: JsonElement) = JsonObject(this + (key to replacement))
private fun rejected(v: JsonObject) = check(RustTierTrialUiReceipt.decode(v.toString()) == null)

class RustTierTrialUiReceiptTest {
    @Test
    fun listenerReceiptsAreBoundToTheirOwnInstallationAndConfirmedListenerCount() {
        val envelope = receipt().change("controllerScopeReady", JsonPrimitive(true))
            .change("ownerInstallationSequence", JsonPrimitive(23))
            .change("ownerListenerGeneration", JsonPrimitive(8))
        val scope = owner().change("ownerInstallationSequence", JsonPrimitive(23))
            .change("runtimeInstance", JsonPrimitive("test-run"))
            .change("listenerGeneration", JsonPrimitive(8))
            .change("configurationGeneration", JsonPrimitive(15))
            .change("authorizationGeneration", JsonPrimitive(9))
            .change("preferenceRevision", JsonPrimitive(7))
        val port = buildJsonObject {
            put("version", 2)
            put("installationObserved", true)
            put("observation", scope)
            put("state", "Applied")
            put("entrance", "192.0.2.11")
            put("activeListeners", 2)
            put("retirementConfirmed", false)
        }
        fun decode(payload: JsonObject) = checkNotNull(RustTierTrialUiReceipt.decode(
            envelope.change("hostedServicePort", payload).toString(),
        )).servicePorts
        val active = checkNotNull(decode(port))
        check(active.activeListeners == 2 && active.preferenceRevision == 7L)
        check(active.entrance == "192.0.2.11" && active.runtime.runtimeInstance == "test-run")
        check(active.runtime.installationGeneration == 8L && active.installation == 23L)
        for (invalid in listOf(
            scope.change("ownerInstallationSequence", JsonPrimitive(22)),
            scope.change("ownerAttachment", JsonPrimitive(20)),
            scope.change("listenerGeneration", JsonPrimitive(7)),
            scope.change("runtimeInstance", JsonPrimitive("")),
            scope.change("preferenceRevision", JsonPrimitive(-1)),
        )) check(decode(port.change("observation", invalid)) == null)
        check(decode(port.change("activeListeners", JsonPrimitive(0))) == null)
        check(decode(port.change("retirementConfirmed", JsonPrimitive(true))) == null)
        val stopped = port.change("activeListeners", JsonPrimitive(0))
            .change("state", JsonPrimitive("Withdrawn"))
        check(decode(stopped) == null)
        check(decode(stopped.change("retirementConfirmed", JsonPrimitive(true)))?.retirementConfirmed == true)
    }

    @Test
    fun keepsLegacyManagementWhileNegotiatingASeparateLocalVersion() {
        val extension = owner().change("version", JsonPrimitive(1))
            .change("ownerInstallationSequence", JsonPrimitive(23))
        val ready = receipt().change("controllerScopeReady", JsonPrimitive(true))
            .change("ownerInstallationSequence", JsonPrimitive(23))
        val advertised = ready.change("hostedMoonProbe", extension)
        val legacy = checkNotNull(RustTierTrialUiReceipt.decode(advertised.toString()))
        check(legacy.support == platformHostedOperations && legacy.moonProbeScope == null)
        val unsupported = checkNotNull(RustTierTrialUiReceipt.decode(advertised.toString(), 2))
        check(unsupported.support == legacy.support && unsupported.moonProbeScope == null)
        val negotiated = checkNotNull(RustTierTrialUiReceipt.decode(advertised.toString(), 1))
        check(negotiated.support == legacy.support && negotiated.connection == legacy.connection)
        check(negotiated.moonProbeScope?.installationSequence == 23L)
        check(RustTierTrialUiReceipt.decode(ready.toString(), 1)?.moonProbeScope == null)
        rejected(ready.change(
            "supportedOperations",
            JsonArray((platformHostedOperations.map { it.name } + "ProbeMoon").map(::JsonPrimitive)),
        ))
    }

    @Test
    fun ignoresWrongVersionsOrUnboundExtensionsWithoutDroppingState() {
        val extension = owner().change("version", JsonPrimitive(1))
            .change("ownerInstallationSequence", JsonPrimitive(23))
        val advertised = receipt().change("controllerScopeReady", JsonPrimitive(true))
            .change("ownerInstallationSequence", JsonPrimitive(23))
            .change("hostedMoonProbe", extension)
        val badExtensions = mapOf(
            "version" to JsonPrimitive("1"),
            "ownerAttachment" to JsonPrimitive(20),
            "ownerSelectionGeneration" to JsonPrimitive(6),
            "ownerPhysicalEpoch" to JsonPrimitive(8),
            "ownerInstallationSequence" to JsonPrimitive(24),
        ).map { (key, value) -> advertised.change("hostedMoonProbe", extension.change(key, value)) }
        for (bad in badExtensions + advertised.change("controllerScopeReady", JsonPrimitive(false))) {
            val retained = checkNotNull(RustTierTrialUiReceipt.decode(bad.toString(), 1))
            check(retained.support == platformHostedOperations && retained.moonProbeScope == null)
        }
    }

    @Test
    fun requiresVerifiedBackendAndFiltersRetiredEvents() {
        val r = receipt()
        val live = checkNotNull(RustTierTrialUiReceipt.decode(r.toString()))
        check(live.events.size == 1 && live.events.single().kind == "peerSpeed")
        val cursor = RustTierTrialUiEventCursor(live.owner)
        check(cursor.take(live).map { it.sequence } == listOf(1L))
        check(cursor.take(live).isEmpty())
        val repeated = checkNotNull(RustTierTrialUiReceipt.decode(r.change(
            "events", JsonArray(listOf(event(seq = 3), event(seq = 2), event(seq = 2), event(seq = 0), event(epoch = 6, seq = 4))),
        ).toString()))
        check(cursor.take(repeated).map { it.sequence } == listOf(2L, 3L))
        check(cursor.take(repeated).isEmpty())
        check(live.owner.attachment == 19L && live.owner.selectionGeneration == 5L && live.owner.physicalEpoch == 7L)
        check(live.support == platformHostedOperations)
        check(live.connection["profiles"].toString().contains("REQUESTING_CONFIGURATION"))
        rejected(r.change("backend", JsonPrimitive("zerotier")))
        rejected(r.change("sdkSource", JsonPrimitive("0".repeat(40))))
        rejected(r.change("sdkSourceArchiveSha256", JsonPrimitive("0".repeat(64))))
        rejected(r.change("verifiedCurrentPrivateScope", JsonPrimitive(false)))
        rejected(r.change("verifiedCurrentPrivateScope", JsonPrimitive("true")))
        rejected(r.change("fullNativeDiagnosticsEnabled", JsonPrimitive(true)))
        rejected(r.change("ownerAttachment", JsonPrimitive(0)))
        rejected(r.change("ownerPhysicalEpoch", JsonPrimitive(-1)))
        rejected(r.change("ownerSelectionGeneration", JsonPrimitive("5")))
        rejected(r.change("connection", buildJsonObject { put("nodeId", "0011223344") }))
        check(RustTierTrialUiReceipt.decode(r.change("supportedOperations", JsonArray(emptyList()))
            .toString())?.support?.isEmpty() == true)
        rejected(r.change("supportedOperations", JsonArray((HostedUiOperation.entries.map { it.name } + "ProbeMoon").map(::JsonPrimitive))))
        for (unavailable in platformHostedOperations) {
            rejected(r.change("supportedOperations", JsonArray(platformHostedOperations
                .filterNot { it == unavailable }.map { JsonPrimitive(it.name) })))
        }
        check(RustTierTrialUiReceipt.decode("[" + " ".repeat(262_144) + "]") == null)
    }
}
