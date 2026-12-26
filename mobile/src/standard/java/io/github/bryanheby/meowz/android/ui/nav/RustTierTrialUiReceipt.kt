package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.PortMappingDraft
import org.rusttier.android.sdkui.HostedPortRuntimeOwner

internal enum class HostedUiOperation {
    ObservePeers,
    RefreshPeers,
    ViewMoons,
    UpdateMoons,
}

internal val hostedManagementOperations: Set<HostedUiOperation> = setOf(
    HostedUiOperation.ObservePeers,
    HostedUiOperation.RefreshPeers,
    HostedUiOperation.ViewMoons,
    HostedUiOperation.UpdateMoons,
)

internal enum class HostedPeerRefreshResult {
    Success,
    Timeout,
    Cancelled,
    Failure,
}

internal data class HostedSdkIdentity(
    val revision: String,
    val sourceArchiveSha256: String,
)

internal data class HostedMoonProbeScope(
    val attachment: Long,
    val selectionGeneration: Long,
    val physicalEpoch: Long,
    val installationSequence: Long,
)

internal data class HostedMoonDiagnosticsAuthority(
    val scope: HostedMoonProbeScope,
    val network: String,
)

internal enum class HostedMoonAction { Latency, Upload, Download, Both }

internal enum class HostedMoonFailure {
    Denied,
    Unsupported,
    DnsFailed,
    Timeout,
    TargetChanged,
    Retired,
    Cancelled,
    Busy,
    Unconfirmed,
    ConnectFailed,
    QualificationUnconfirmed,
    MeasurementUnconfirmed,
    NoReceipt,
    Unavailable,
}

internal data class HostedMoonTarget(
    val world: String,
    val revision: Long,
    val root: String,
    val endpoint: String,
)

internal data class HostedMoonRequest(
    val id: String,
    val authority: HostedMoonDiagnosticsAuthority,
    val target: HostedMoonTarget,
    val action: HostedMoonAction,
    val durationMs: Int = 1_000,
)

internal data class HostedMoonDirection(
    val bytesReceived: Long,
    val durationMs: Double,
    val confirmedZero: Boolean = false,
)

internal sealed interface HostedMoonResult {
    data class Latency(val elapsedMs: Long, val exportReport: String? = null) : HostedMoonResult
    data class Speed(
        val latencyMs: Double?,
        val upload: HostedMoonDirection?,
        val download: HostedMoonDirection?,
        val exportReport: String? = null,
    ) : HostedMoonResult
    data class Failed(
        val reason: HostedMoonFailure,
        val localMembershipUnconfirmed: Boolean = false,
        val exportReport: String? = null,
    ) : HostedMoonResult
}

/**
 * Evidence returned by the same-UID service for the currently attached runtime.
 * The UI bridge must use precisely these generations on every Binder call.
 */
internal data class RustTierTrialUiOwnerKey(
    val attachment: Long,
    val selectionGeneration: Long,
    val physicalEpoch: Long,
)

internal data class HostedPortSettingsReceipt(
    val runtime: HostedPortRuntimeOwner,
    val preferenceRevision: Long,
    val activeListeners: Int,
    val retirementConfirmed: Boolean,
    val entrance: String?,
    val configurationGeneration: Long?,
    val authorizationGeneration: Long?,
    val state: HostedPortControlState,
    val installation: Long? = null,
    val interfaceName: String? = null,
    val issue: String? = null,
)

internal data class RustTierTrialUiEvent(val sequence: Long, val kind: String, val payload: JsonObject)

/** Scope a non-destructive event-ring read to one exact attached owner generation. */
internal class RustTierTrialUiEventCursor(private val owner: RustTierTrialUiOwnerKey) {
    private var through = 0L

    fun take(receipt: RustTierTrialUiReceipt): List<RustTierTrialUiEvent> {
        if (receipt.owner != owner) return emptyList()
        return receipt.events.sortedBy { it.sequence }.filter { e ->
            if (e.sequence <= through) return@filter false
            through = e.sequence
            true
        }
    }
}

internal class RustTierTrialUiReceipt private constructor(
    val owner: RustTierTrialUiOwnerKey,
    val sdk: HostedSdkIdentity,
    val support: Set<HostedUiOperation>,
    val moonProbeScope: HostedMoonProbeScope?,
    val moonDiagnostics: HostedMoonDiagnosticsAuthority?,
    val servicePorts: HostedPortSettingsReceipt?,
    val connection: JsonObject,
    val events: List<RustTierTrialUiEvent>,
    val reviewNetwork: String?,
    val reviewRevision: ULong?,
    val installationSequence: Long?,
) {
    companion object {
        // Matches HostedVpnOwner.PRODUCT_TREE / RUSTTIER_ARCHIVE in :core.
        val expectedSdk = HostedSdkIdentity(
            revision = "f9cba944f5d4f2dbe3269704ac1e9334487f7752",
            sourceArchiveSha256 = "094e0a3d9044bbf2ca6e7004b687d66571d92b16e4625a048df48f075a500155",
        )
        private val supportedKinds = setOf("connection", "moons", "moonProbe", "peerSpeed")
        private val exactStatusKeys = setOf("nodeId", "profiles", "peers")

        fun decode(value: String?, localMoonProbeVersion: Long? = null): RustTierTrialUiReceipt? {
            if (value == null || value.length > 262_144) return null
            val envelope = runCatching { Json.parseToJsonElement(value) }.getOrNull() as? JsonObject ?: return null
            if (envelope.text("backend") != "rusttier-one" ||
                envelope.text("sdkVersion") != "0.1.0" ||
                envelope.text("sdkSource") != expectedSdk.revision ||
                envelope.text("sdkSourceArchiveSha256") != expectedSdk.sourceArchiveSha256 ||
                envelope.flag("verifiedCurrentPrivateScope") != true ||
                envelope.flag("fullNativeDiagnosticsEnabled") != false
            ) return null
            val owner = envelope.ownerKey() ?: return null
            val items = envelope["supportedOperations"] as? JsonArray ?: return null
            val supported = items.mapNotNull { element ->
                val name = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                HostedUiOperation.entries.firstOrNull { it.name == name }
            }
            val capabilities = supported.toSet()
            if (supported.size != items.size || supported.size != capabilities.size ||
                (capabilities != hostedManagementOperations && capabilities.isNotEmpty())
            ) return null
            val connection = envelope["connection"] as? JsonObject ?: return null
            if (!connection.keys.containsAll(exactStatusKeys) ||
                connection["profiles"] !is JsonArray || connection["peers"] !is JsonArray
            ) return null
            val events = (envelope["events"] as? JsonArray)?.mapNotNull { entry ->
                val e = entry as? JsonObject ?: return@mapNotNull null
                if (e.ownerKey() != owner) return@mapNotNull null
                val seq = e.number("eventSeq")?.takeIf { it > 0 } ?: return@mapNotNull null
                val kind = e.text("kind")?.takeIf(supportedKinds::contains) ?: return@mapNotNull null
                val payload = e["payload"] as? JsonObject ?: return@mapNotNull null
                RustTierTrialUiEvent(seq, kind, payload)
            }.orEmpty()
            val moonProbeScope = if (capabilities == hostedManagementOperations &&
                envelope.flag("controllerScopeReady") == true
            ) envelope.moonProbeScope(owner, localMoonProbeVersion) else null
            val moonNetwork = (envelope["hostedMoonProbe"] as? JsonObject)?.text("network")
                ?.takeIf { it.matches(Regex("[0-9a-f]{16}")) && it != "0000000000000000" && it == envelope.text("reviewNetwork") }
            val diagnostics = moonProbeScope?.let { scope ->
                moonNetwork?.let { network -> HostedMoonDiagnosticsAuthority(scope, network) }
            }
            return RustTierTrialUiReceipt(
                owner, expectedSdk, capabilities, moonProbeScope, diagnostics,
                envelope.servicePorts(owner), connection, events,
                envelope.text("reviewNetwork"), envelope.text("reviewRevision")?.toULongOrNull(),
                envelope.number("ownerInstallationSequence")?.takeIf { it > 0L },
            )
        }

        private fun JsonObject.text(name: String) =
            (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.flag(name: String) =
            (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

        private fun JsonObject.number(name: String) =
            (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

        private fun JsonObject.servicePorts(owner: RustTierTrialUiOwnerKey): HostedPortSettingsReceipt? {
            if (flag("controllerScopeReady") != true) return null
            val installed = number("ownerInstallationSequence")?.takeIf { it > 0L } ?: return null
            val port = get("hostedServicePort") as? JsonObject ?: return null
            if (port.number("version") != 2L || port.flag("installationObserved") != true) return null
            val observation = port["observation"] as? JsonObject ?: return null
            if (observation.ownerKey() != owner || observation.number("ownerInstallationSequence") != installed) return null
            val run = observation.text("runtimeInstance")?.takeIf { it.isNotBlank() } ?: return null
            val listener = number("ownerListenerGeneration")?.takeIf { it > 0L } ?: return null
            if (observation.number("listenerGeneration") != listener) return null
            val revision = observation.number("preferenceRevision")?.takeIf { it >= 0L } ?: return null
            val count = port.number("activeListeners")?.takeIf { it in 0L..PortMappingDraft.MAX_TOTAL_PORTS.toLong() }
                ?.toInt() ?: return null
            val retired = port.flag("retirementConfirmed") ?: return null
            val configuration = observation.number("configurationGeneration")?.takeIf { it >= 0L }
            val authorization = observation.number("authorizationGeneration")?.takeIf { it > 0L }
            val state = HostedPortControlState.entries.firstOrNull { it.name == port.text("state") } ?: return null
            if ((state == HostedPortControlState.Applied) != (count > 0)) return null
            if (retired && state != HostedPortControlState.Withdrawn && state != HostedPortControlState.Disabled) return null
            if (state == HostedPortControlState.Withdrawn && !retired) return null
            if (state != HostedPortControlState.Disabled && (configuration == null || configuration == 0L || authorization == null)) {
                return null
            }
            return HostedPortSettingsReceipt(
                runtime = HostedPortRuntimeOwner(run, owner.attachment, listener),
                preferenceRevision = revision,
                activeListeners = count,
                retirementConfirmed = retired,
                entrance = port.text("entrance"),
                configurationGeneration = configuration,
                authorizationGeneration = authorization,
                state = state,
                installation = installed,
                interfaceName = port.text("interfaceName"),
                issue = port.text("issue"),
            )
        }

        private fun JsonObject.moonProbeScope(owner: RustTierTrialUiOwnerKey, localVersion: Long?): HostedMoonProbeScope? {
            if (localVersion != 1L) return null
            val supported = get("hostedMoonProbe") as? JsonObject ?: return null
            if (supported.number("version") != localVersion || supported.ownerKey() != owner) return null
            val installed = number("ownerInstallationSequence")?.takeIf { it > 0 } ?: return null
            if (supported.number("ownerInstallationSequence") != installed) return null
            return HostedMoonProbeScope(owner.attachment, owner.selectionGeneration, owner.physicalEpoch, installed)
        }

        private fun JsonObject.ownerKey(): RustTierTrialUiOwnerKey? {
            val attachment = number("ownerAttachment")?.takeIf { it > 0 } ?: return null
            val generation = number("ownerSelectionGeneration")?.takeIf { it >= 0 } ?: return null
            val epoch = number("ownerPhysicalEpoch")?.takeIf { it >= 0 } ?: return null
            return RustTierTrialUiOwnerKey(attachment, generation, epoch)
        }
    }
}
