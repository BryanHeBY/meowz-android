// Adapter bridging :sdk hosted port-forwarding stores/control into :ui's RustTierPortForwardingHost.
package org.rusttier.android.sdkui

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.HostedPortForwardingControl
import org.rusttier.android.HostedPortPreferenceStore
import org.rusttier.android.MappedTransport
import org.rusttier.android.PortDraftSaveResult
import org.rusttier.android.PortDraftSnapshot
import org.rusttier.android.PortMappingDraft
import org.rusttier.android.RustTierPortDraftStore
import org.rusttier.android.ui.PortForwardActiveStatus
import org.rusttier.android.ui.PortForwardBoundEndpoint
import org.rusttier.android.ui.PortForwardCapabilities
import org.rusttier.android.ui.PortForwardConfig
import org.rusttier.android.ui.PortForwardPhase
import org.rusttier.android.ui.PortForwardProtocol
import org.rusttier.android.ui.PortForwardRule
import org.rusttier.android.ui.PortForwardSummary
import org.rusttier.android.ui.RustTierPortForwardingHost

data class HostedPortForwardingRuntimeSnapshot(
    val supported: Boolean = true,
    val activeNetworkId: String? = null,
    val availableEntrances: List<String> = emptyList(),
    val readback: HostedPortControlReadback = HostedPortControlReadback(),
    val activeConfigurationGeneration: Long? = null,
    val boundInterfaceName: String? = null,
    val boundEntranceAddress: String? = null,
    val lastError: String? = null,
    val withdrawalUnconfirmed: Boolean = false,
    val installation: Long? = null,
    val runId: String? = null,
    val ownerAttachment: Long? = null,
    val preferenceRevision: Long? = null,
)

/**
 * Thin runtime bridge implemented by the host (typically forwarded over AIDL to the
 * VPN process that owns [HostedPortForwardingControl]).
 */
interface HostedPortForwardingRuntimeBridge {
    val runtimeState: StateFlow<HostedPortForwardingRuntimeSnapshot>

    suspend fun enablePersistent(
        configurationGeneration: Long,
        entrance: String?,
        expectedPreferenceRevision: Long,
    ): String?

    suspend fun disablePersistent(expectedPreferenceRevision: Long): String?
}

/** Default in-process bridge wrapping a [HostedPortForwardingControl] directly. */
class InProcessHostedPortForwardingBridge(
    private val preferences: HostedPortPreferenceStore,
    private val control: () -> HostedPortForwardingControl?,
    private val sequence: () -> Long,
    override val runtimeState: StateFlow<HostedPortForwardingRuntimeSnapshot>,
) : HostedPortForwardingRuntimeBridge {
    override suspend fun enablePersistent(
        configurationGeneration: Long,
        entrance: String?,
        expectedPreferenceRevision: Long,
    ): String? {
        val controller = control() ?: return "stale_owner"
        val selection = HostedPortForwardingControl.Selection.create(configurationGeneration, entrance)
            ?: return "invalid_selection"
        return controller.enablePersistent(
            sequence = sequence(),
            selected = selection,
            preferences = preferences,
            expectedRevision = expectedPreferenceRevision,
        )
    }

    override suspend fun disablePersistent(expectedPreferenceRevision: Long): String? =
        HostedPortForwardingControl.disablePersistent(
            preferences = preferences,
            expectedRevision = expectedPreferenceRevision,
            controller = control(),
        )
}

object HostedPortForwardingMapper {
    val hostedCapabilities: PortForwardCapabilities = PortForwardCapabilities(
        allowedProtocols = setOf(
            PortForwardProtocol.Tcp,
            PortForwardProtocol.Udp,
            PortForwardProtocol.Both,
        ),
        supportsPerRuleToggle = true,
        supportsRuleLabels = true,
        forbidsDebugPorts = true,
        supportsIpv6Sources = false,
        requiresRulesToEnable = true,
        supportsEntranceSelection = true,
        hostedScopeNotice = true,
    )

    fun toRule(draft: PortMappingDraft): PortForwardRule = PortForwardRule(
        protocol = when (draft.transport) {
            MappedTransport.TCP -> PortForwardProtocol.Tcp
            MappedTransport.UDP -> PortForwardProtocol.Udp
            MappedTransport.BOTH -> PortForwardProtocol.Both
        },
        listenPort = draft.entry.first,
        listenPortEnd = draft.entry.last.takeIf { it != draft.entry.first },
        targetAddress = draft.targetAddress ?: PortMappingDraft.DEFAULT_EDITOR_TARGET,
        targetPort = draft.service.first,
        enabled = draft.enabled,
        label = draft.label,
    )

    fun toDraft(rule: PortForwardRule): PortMappingDraft? {
        val transport = when (rule.protocol) {
            PortForwardProtocol.Tcp -> MappedTransport.TCP
            PortForwardProtocol.Udp -> MappedTransport.UDP
            PortForwardProtocol.Both -> MappedTransport.BOTH
        }
        val clean = rule.normalized()
        return PortMappingDraft.validate(
            transport = transport,
            entry = clean.listenDisplay(),
            service = if (clean.effectiveListenEnd == clean.listenPort) {
                clean.targetPort.toString()
            } else {
                "${clean.targetPort}-${clean.targetPortEnd}"
            },
            target = clean.targetAddress,
            enabled = clean.enabled,
            label = clean.label,
        )
    }

    fun buildSummary(
        drafts: PortDraftSnapshot?,
        preference: HostedPortPreferenceStore.Snapshot,
        runtime: HostedPortForwardingRuntimeSnapshot,
        draftError: String? = null,
        strings: HostedUiStrings = HostedUiStrings.English,
    ): PortForwardSummary {
        val desired = preference.desired
        val enabled = desired != null
        val rules = drafts?.rules.orEmpty().map(::toRule)
        val allowedSources = drafts?.sources?.text
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            .orEmpty()
        val entrance = desired?.entrance
        val readbackState = runtime.readback.state.takeIf { runtime.matches(preference) }
        val phase = when {
            !runtime.supported -> PortForwardPhase.Unavailable
            !enabled && runtime.withdrawalUnconfirmed -> PortForwardPhase.Stopping
            !enabled -> PortForwardPhase.Off
            readbackState == HostedPortControlState.WithdrawalPending -> PortForwardPhase.Stopping
            drafts == null -> PortForwardPhase.Waiting
            desired.configurationGeneration != drafts.generation -> PortForwardPhase.NeedsReapply
            readbackState == HostedPortControlState.Applied -> PortForwardPhase.Active
            readbackState == HostedPortControlState.Prepared ||
                readbackState == HostedPortControlState.ReadyForAdmission -> PortForwardPhase.Applying
            else -> PortForwardPhase.Waiting
        }
        val active = phase == PortForwardPhase.Active
        val boundEndpoints = if (active && runtime.boundInterfaceName != null && runtime.boundEntranceAddress != null) {
            listOf(PortForwardBoundEndpoint(runtime.boundInterfaceName, runtime.boundEntranceAddress))
        } else {
            emptyList()
        }
        val activeListeners = if (active && drafts != null) {
            drafts.rules.filter(PortMappingDraft::enabled)
                .flatMap(PortMappingDraft::expandTransports)
                .sumOf { it.entry.last - it.entry.first + 1 }
        } else {
            0
        }
        val statusDetail = strings.portForwardPhaseDetail(phase)
        val lastError = draftError
            ?: preference.issue?.let { describeIssue(preferenceIssueCode(it), strings) }
            ?: runtime.readback.issue?.takeIf { readbackState != null }?.let { describeIssue(it, strings) }
            ?: runtime.lastError
            ?: if (!enabled && runtime.withdrawalUnconfirmed) {
                strings.portForwardIssue("withdrawal_unconfirmed")
            } else {
                null
            }
        return PortForwardSummary(
            config = PortForwardConfig(
                enabled = enabled,
                allowedSources = allowedSources,
                rules = rules,
                entranceAddress = entrance,
                draftGeneration = drafts?.generation,
                preferenceRevision = preference.revision,
            ),
            supported = runtime.supported,
            active = PortForwardActiveStatus(
                active = active,
                activeListeners = activeListeners,
                boundEndpoints = boundEndpoints,
                lastError = lastError,
                phase = phase,
                statusDetail = statusDetail,
            ),
            lastError = lastError,
            capabilities = hostedCapabilities,
            availableEntrances = runtime.availableEntrances,
        )
    }

    fun describeIssue(code: String, strings: HostedUiStrings = HostedUiStrings.English): String =
        strings.portForwardIssue(code)

    internal fun preferenceIssueCode(issue: HostedPortPreferenceStore.Issue): String = when (issue) {
        HostedPortPreferenceStore.Issue.Corrupt -> "preference_corrupt"
        HostedPortPreferenceStore.Issue.Unavailable -> "preference_unavailable"
        HostedPortPreferenceStore.Issue.RevisionExhausted -> "preference_revision_exhausted"
    }
}

class HostedPortForwardingHostAdapter(
    private val draftStore: RustTierPortDraftStore,
    private val preferenceStore: HostedPortPreferenceStore,
    private val bridge: HostedPortForwardingRuntimeBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val strings: HostedUiStrings = HostedUiStrings.English,
    withdrawalFile: File? = null,
) : RustTierPortForwardingHost {
    constructor(
        context: Context,
        draftStore: RustTierPortDraftStore,
        preferenceStore: HostedPortPreferenceStore,
        bridge: HostedPortForwardingRuntimeBridge,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    ) : this(
        draftStore = draftStore,
        preferenceStore = preferenceStore,
        bridge = bridge,
        ioDispatcher = ioDispatcher,
        scope = scope,
        strings = HostedUiStrings.from(context),
        withdrawalFile = File(
            context.createDeviceProtectedStorageContext().noBackupFilesDir,
            "meowz-port-withdrawal",
        ),
    )
    private val withdrawal = HostedPortWithdrawal(withdrawalFile)
    private val changes = Mutex()
    private val summaryState = MutableStateFlow(readSummary(bridge.runtimeState.value))
    override val summaryFlow: StateFlow<PortForwardSummary> = summaryState.asStateFlow()

    init {
        scope.launch {
            bridge.runtimeState.collectLatest { loadSummary() }
        }
    }

    override suspend fun loadSummary(): PortForwardSummary = withContext(ioDispatcher) {
        changes.withLock { refresh() }
    }

    private fun refresh(): PortForwardSummary =
        readSummary(bridge.runtimeState.value).also { summaryState.value = it }

    private suspend fun mutate(operation: suspend () -> Unit): Result<PortForwardSummary> =
        withContext(ioDispatcher) {
            changes.withLock {
                try {
                    operation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return@withLock Result.failure(error)
                } finally {
                    // A draft or preference may have committed even when the bridge reply was lost.
                    refresh()
                }
                Result.success(summaryState.value)
            }
        }

    private fun checkPreference(config: PortForwardConfig, preference: HostedPortPreferenceStore.Snapshot) {
        preference.issue?.let {
            error(strings.portForwardIssue(HostedPortForwardingMapper.preferenceIssueCode(it)))
        }
        if ((config.preferenceRevision ?: 0L) != preference.revision) {
            error(strings.portForwardIssue("preference_changed"))
        }
    }

    override suspend fun saveConfig(config: PortForwardConfig): Result<PortForwardSummary> =
        mutate {
            val currentDrafts = draftStore.load()
            if ((config.draftGeneration ?: 0L) != currentDrafts.generation) {
                error(strings.portForwardChangedDrafts)
            }
            val currentPreference = preferenceStore.load()
            checkPreference(config, currentPreference)
            val targetDrafts = config.rules.map { rule ->
                HostedPortForwardingMapper.toDraft(rule)
                    ?: error(strings.portForwardInvalidRule(rule.listenDisplay(), rule.targetDisplay()))
            }
            val targetSources = config.allowedSources.joinToString(", ")
            val draftsChanged = targetDrafts != currentDrafts.rules ||
                targetSources != currentDrafts.sources.text
            val updatedDrafts = if (draftsChanged) {
                when (val saved = draftStore.save(currentDrafts, targetDrafts, targetSources)) {
                    is PortDraftSaveResult.Saved -> saved.snapshot
                    PortDraftSaveResult.Invalid -> error(strings.portForwardInvalidDrafts)
                    PortDraftSaveResult.Conflict -> error(strings.portForwardConflictDrafts)
                    PortDraftSaveResult.Changed -> error(strings.portForwardChangedDrafts)
                }
            } else {
                currentDrafts
            }

            val runtime = bridge.runtimeState.value
            val wasEnabled = currentPreference.desired != null
            if (!config.enabled) {
                if (wasEnabled) {
                    withdrawal.observe(currentPreference, runtime, disabling = true)
                    val issue = bridge.disablePersistent(currentPreference.revision)
                    if (issue != null) error(strings.portForwardIssue(issue))
                }
            } else {
                if (updatedDrafts.rules.none(PortMappingDraft::enabled)) {
                    error(strings.portForwardNoEnabledRules)
                }
                val entrance = if (!wasEnabled) {
                    config.entranceAddress ?: runtime.availableEntrances.singleOrNull()
                } else {
                    config.entranceAddress
                }
                val needEnable = !wasEnabled || currentPreference.desired?.entrance != entrance
                if (needEnable) {
                    val savedDesired = currentPreference.desired
                    val canClearOffline = savedDesired != null &&
                        entrance == null &&
                        runtime.activeNetworkId == null &&
                        runtime.readback.state !in activeReadbackStates
                    if (canClearOffline) {
                        when (val write = preferenceStore.enable(
                            expected = currentPreference,
                            network = savedDesired.network,
                            configurationGeneration = savedDesired.configurationGeneration,
                            entrance = null,
                        )) {
                            is HostedPortPreferenceStore.WriteResult.Saved -> Unit
                            is HostedPortPreferenceStore.WriteResult.Changed ->
                                error(strings.portForwardIssue("preference_changed"))
                            HostedPortPreferenceStore.WriteResult.InvalidSelection ->
                                error(strings.portForwardIssue("invalid_selection"))
                            is HostedPortPreferenceStore.WriteResult.Failed ->
                                error(
                                    strings.portForwardIssue(
                                        HostedPortForwardingMapper.preferenceIssueCode(write.issue),
                                    ),
                                )
                        }
                    } else {
                        val issue = bridge.enablePersistent(
                            configurationGeneration = updatedDrafts.generation,
                            entrance = entrance,
                            expectedPreferenceRevision = currentPreference.revision,
                        )
                        if (issue != null) error(strings.portForwardIssue(issue))
                    }
                }
            }
        }

    override suspend fun reapply(): Result<PortForwardSummary> {
        val opened = summaryState.value.config
        return mutate {
            val drafts = draftStore.load()
            val preference = preferenceStore.load()
            checkPreference(opened, preference)
            if (!opened.enabled || preference.desired == null) error(strings.portForwardIssue("preference_changed"))
            if (opened.draftGeneration != drafts.generation) error(strings.portForwardChangedDrafts)
            if (drafts.rules.none(PortMappingDraft::enabled)) {
                error(strings.portForwardNoEnabledRules)
            }
            val runtime = bridge.runtimeState.value
            val entrance = preference.desired?.entrance ?: runtime.availableEntrances.singleOrNull()
            val issue = bridge.enablePersistent(
                configurationGeneration = drafts.generation,
                entrance = entrance,
                expectedPreferenceRevision = preference.revision,
            )
            if (issue != null) error(strings.portForwardIssue(issue))
        }
    }

    private fun readSummary(runtime: HostedPortForwardingRuntimeSnapshot): PortForwardSummary {
        var draftError: String? = null
        val drafts = runCatching { draftStore.load() }.getOrElse { error ->
            draftError = error.message ?: strings.portForwardIssue("configuration_unreadable")
            null
        }
        val preference = preferenceStore.load()
        val effectiveRuntime = if (withdrawal.observe(preference, runtime)) {
            runtime.copy(withdrawalUnconfirmed = true)
        } else {
            runtime
        }
        return HostedPortForwardingMapper.buildSummary(drafts, preference, effectiveRuntime, draftError, strings)
    }

    private companion object {
        val activeReadbackStates = setOf(
            HostedPortControlState.ReadyForAdmission,
            HostedPortControlState.Prepared,
            HostedPortControlState.Applied,
        )
    }
}
