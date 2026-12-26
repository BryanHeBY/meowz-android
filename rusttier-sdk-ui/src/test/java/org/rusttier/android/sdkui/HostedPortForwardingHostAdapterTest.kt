package org.rusttier.android.sdkui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.HostedPortPreferenceStore
import org.rusttier.android.RustTierPortDraftStore
import org.rusttier.android.ui.PortForwardConfig
import org.rusttier.android.ui.PortForwardPhase
import org.rusttier.android.ui.PortForwardProtocol
import org.rusttier.android.ui.PortForwardRule

@OptIn(ExperimentalCoroutinesApi::class)
class HostedPortForwardingHostAdapterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeBridge(
        private val prefStore: HostedPortPreferenceStore,
        private val networkId: Long = 0xfedcba9876543210UL.toLong(),
    ) : HostedPortForwardingRuntimeBridge {
        var enableCalls = 0
        var disableCalls = 0
        var lastEnabledGen: Long? = null
        var lastEntrance: String? = null
        var failEnableWith: String? = null
        var failDisableWith: String? = null
        var beforeDisable: (() -> Unit)? = null
        override val runtimeState = MutableStateFlow(
            HostedPortForwardingRuntimeSnapshot(
                supported = true,
                activeNetworkId = "fedcba9876543210",
                installation = 22L,
                runId = "run-a",
                ownerAttachment = 17L,
                preferenceRevision = 0L,
                availableEntrances = listOf("10.244.4.10", "10.244.4.11"),
                boundInterfaceName = "tun0",
                boundEntranceAddress = "10.244.4.10",
            ),
        )

        override suspend fun enablePersistent(
            configurationGeneration: Long,
            entrance: String?,
            expectedPreferenceRevision: Long,
        ): String? {
            enableCalls++
            failEnableWith?.let { return it }
            lastEnabledGen = configurationGeneration
            lastEntrance = entrance
            val current = prefStore.load()
            if (current.revision != expectedPreferenceRevision) return "preference_changed"
            val saved = prefStore.enable(current, networkId, configurationGeneration, entrance)
            check(saved is HostedPortPreferenceStore.WriteResult.Saved)
            runtimeState.value = runtimeState.value.copy(
                preferenceRevision = saved.snapshot.revision,
                readback = HostedPortControlReadback(HostedPortControlState.Applied, 1L, null),
                activeConfigurationGeneration = configurationGeneration,
                boundEntranceAddress = entrance,
            )
            return null
        }

        override suspend fun disablePersistent(expectedPreferenceRevision: Long): String? {
            disableCalls++
            beforeDisable?.invoke()
            val current = prefStore.load()
            if (current.revision != expectedPreferenceRevision) return "preference_changed"
            val saved = prefStore.disable(current)
            check(saved is HostedPortPreferenceStore.WriteResult.Saved)
            failDisableWith?.let { return it }
            runtimeState.value = runtimeState.value.copy(
                preferenceRevision = saved.snapshot.revision,
                readback = HostedPortControlReadback(HostedPortControlState.Withdrawn, 1L, null),
            )
            return null
        }
    }

    @Test
    fun savesV1RulesEnablesDetectsNeedsReapplyAndReapplies() = runTest {
        val dir = tempFolder.newFolder("adapter")
        val draftStore = RustTierPortDraftStore.inStorage(dir)
        val prefStore = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(prefStore)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val adapter = HostedPortForwardingHostAdapter(
            draftStore = draftStore,
            preferenceStore = prefStore,
            bridge = bridge,
            ioDispatcher = dispatcher,
            scope = backgroundScope,
        )

        val rule = PortForwardRule(
            protocol = PortForwardProtocol.Both,
            listenPort = 31022,
            listenPortEnd = 31023,
            targetAddress = "127.0.0.1",
            targetPort = 22022,
            enabled = true,
            label = "SSH",
        )
        val enabledSummary = adapter.saveConfig(
            PortForwardConfig(
                enabled = true,
                allowedSources = listOf("10.244.4.0/24"),
                rules = listOf(rule),
                entranceAddress = "10.244.4.11",
            ),
        ).getOrThrow()
        assertEquals(1, bridge.enableCalls)
        assertEquals("10.244.4.11", bridge.lastEntrance)
        assertEquals(PortForwardPhase.Active, enabledSummary.effectivePhase)
        assertEquals(4, enabledSummary.active.activeListeners)
        assertEquals("SSH", enabledSummary.config.rules.single().label)
        assertTrue(enabledSummary.capabilities.forbidsDebugPorts)
        assertFalse(enabledSummary.capabilities.supportsIpv6Sources)

        // Editing rules while active persists the draft and surfaces NeedsReapply.
        val edited = adapter.saveConfig(
            enabledSummary.config.copy(
                rules = listOf(rule.copy(enabled = false), PortForwardRule(PortForwardProtocol.Tcp, 32000, null, "127.0.0.1", 8080)),
            ),
        ).getOrThrow()
        assertEquals(1, bridge.enableCalls)
        assertEquals(PortForwardPhase.NeedsReapply, edited.effectivePhase)

        val reapplied = adapter.reapply().getOrThrow()
        assertEquals(2, bridge.enableCalls)
        assertEquals(2L, bridge.lastEnabledGen)
        assertEquals(PortForwardPhase.Active, reapplied.effectivePhase)
        assertEquals(1, reapplied.active.activeListeners)

        val disabled = adapter.saveConfig(reapplied.config.copy(enabled = false)).getOrThrow()
        assertEquals(1, bridge.disableCalls)
        assertEquals(PortForwardPhase.Off, disabled.effectivePhase)
        assertFalse(disabled.config.enabled)
    }

    @Test
    fun clearsEntranceOnlineAndOfflineAndDoesNotSpuriouslyReenableOnRuleEdit() = runTest {
        val dir = tempFolder.newFolder("adapter-entrance")
        val draftStore = RustTierPortDraftStore.inStorage(dir)
        val prefStore = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(prefStore)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val adapter = HostedPortForwardingHostAdapter(
            draftStore = draftStore,
            preferenceStore = prefStore,
            bridge = bridge,
            ioDispatcher = dispatcher,
            scope = backgroundScope,
        )

        val rule = PortForwardRule(PortForwardProtocol.Tcp, 31022, null, "127.0.0.1", 22022)
        val enabled = adapter.saveConfig(
            PortForwardConfig(enabled = true, rules = listOf(rule), entranceAddress = "10.244.4.11"),
        ).getOrThrow()
        assertEquals(1, bridge.enableCalls)
        assertEquals("10.244.4.11", enabled.config.entranceAddress)

        // Clearing while online delegates to bridge.enablePersistent with entrance = null.
        val clearedOnline = adapter.saveConfig(enabled.config.copy(entranceAddress = null)).getOrThrow()
        assertEquals(2, bridge.enableCalls)
        assertNull(bridge.lastEntrance)
        assertNull(clearedOnline.config.entranceAddress)
        assertNull(prefStore.load().desired?.entrance)

        // Editing rules while enabled with desired.entrance == null and a single available entrance
        // must not spuriously invoke enablePersistent.
        bridge.runtimeState.value = bridge.runtimeState.value.copy(availableEntrances = listOf("10.244.4.10"))
        val edited = adapter.saveConfig(
            clearedOnline.config.copy(rules = listOf(rule.copy(label = "SSH"))),
        ).getOrThrow()
        assertEquals(2, bridge.enableCalls)
        assertEquals(PortForwardPhase.NeedsReapply, edited.effectivePhase)
        assertNull(edited.config.entranceAddress)

        // Save a specific entrance again, go offline, and verify clearing updates preference directly.
        bridge.runtimeState.value = bridge.runtimeState.value.copy(
            availableEntrances = listOf("10.244.4.10", "10.244.4.11"),
        )
        val pinned = adapter.saveConfig(edited.config.copy(entranceAddress = "10.244.4.11")).getOrThrow()
        assertEquals(3, bridge.enableCalls)
        assertEquals("10.244.4.11", pinned.config.entranceAddress)

        bridge.failEnableWith = "stale_owner"
        bridge.runtimeState.value = bridge.runtimeState.value.copy(
            activeNetworkId = null,
            availableEntrances = emptyList(),
            readback = HostedPortControlReadback(HostedPortControlState.Withdrawn, 2L, null),
            activeConfigurationGeneration = null,
            boundEntranceAddress = null,
        )
        val clearedOffline = adapter.saveConfig(pinned.config.copy(entranceAddress = null)).getOrThrow()
        assertEquals(3, bridge.enableCalls)
        assertNull(clearedOffline.config.entranceAddress)
        assertNull(prefStore.load().desired?.entrance)
        assertEquals(PortForwardPhase.Waiting, clearedOffline.effectivePhase)
    }

    @Test
    fun usesCustomLocalizedStringsForPhaseDetailsAndErrors() = runTest {
        val dir = tempFolder.newFolder("adapter-i18n")
        val draftStore = RustTierPortDraftStore.inStorage(dir)
        val prefStore = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(prefStore)
        val customStrings = object : HostedUiStrings by HostedUiStrings.English {
            override fun portForwardPhaseDetail(phase: PortForwardPhase): String? =
                if (phase == PortForwardPhase.Waiting) "WAIT_LOCALIZED" else null
            override fun portForwardIssue(code: String): String = "ISSUE:$code"
            override val portForwardNoEnabledRules: String = "NO_RULES_LOCALIZED"
        }
        val adapter = HostedPortForwardingHostAdapter(
            draftStore = draftStore,
            preferenceStore = prefStore,
            bridge = bridge,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scope = backgroundScope,
            strings = customStrings,
        )

        val emptyFailure = adapter.saveConfig(PortForwardConfig(enabled = true, rules = emptyList()))
        assertEquals("NO_RULES_LOCALIZED", emptyFailure.exceptionOrNull()?.message)

        bridge.failEnableWith = "stale_owner"
        val rule = PortForwardRule(PortForwardProtocol.Tcp, 31022, null, "127.0.0.1", 22022)
        val staleFailure = adapter.saveConfig(PortForwardConfig(enabled = true, rules = listOf(rule)))
        assertEquals("ISSUE:stale_owner", staleFailure.exceptionOrNull()?.message)

        val savedPref = (prefStore.enable(prefStore.load(), 0xfedcba9876543210UL.toLong(), 1L, null)
            as HostedPortPreferenceStore.WriteResult.Saved).snapshot
        val waitingSummary = HostedPortForwardingMapper.buildSummary(
            drafts = draftStore.load(),
            preference = savedPref,
            runtime = HostedPortForwardingRuntimeSnapshot(supported = true),
            strings = customStrings,
        )
        assertEquals("WAIT_LOCALIZED", waitingSummary.active.statusDetail)
    }

    @Test
    fun offlineDisableKeepsStoppingUntilWithdrawnConfirmed() = runTest {
        val dir = tempFolder.newFolder("adapter-withdrawal")
        val draftStore = RustTierPortDraftStore.inStorage(dir)
        val prefStore = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(prefStore)
        val ledger = dir.resolve("receipt")
        fun open() = HostedPortForwardingHostAdapter(
            draftStore = draftStore,
            preferenceStore = prefStore,
            bridge = bridge,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scope = backgroundScope,
            withdrawalFile = ledger,
        )
        val adapter = open()

        val rule = PortForwardRule(PortForwardProtocol.Tcp, 31022, null, "127.0.0.1", 22022)
        val enabled = adapter.saveConfig(PortForwardConfig(enabled = true, rules = listOf(rule))).getOrThrow()

        val live = bridge.runtimeState.value
        // Disconnect and simulate offline disable returning withdrawal_unconfirmed.
        bridge.runtimeState.value = HostedPortForwardingRuntimeSnapshot(supported = true)
        bridge.failDisableWith = "withdrawal_unconfirmed"
        val result = adapter.saveConfig(enabled.config.copy(enabled = false))
        assertTrue(result.isFailure)
        assertEquals(PortForwardPhase.Stopping, adapter.loadSummary().effectivePhase)

        val reopened = open()
        assertEquals(PortForwardPhase.Stopping, reopened.summaryFlow.value.effectivePhase)
        val withdrawn = live.copy(
            preferenceRevision = prefStore.load().revision,
            readback = HostedPortControlReadback(HostedPortControlState.Withdrawn, 1L, null),
        )
        for (stale in listOf(
            live,
            withdrawn.copy(readback = HostedPortControlReadback()),
            withdrawn.copy(readback = HostedPortControlReadback(HostedPortControlState.Withdrawn, 2L, null)),
            withdrawn.copy(preferenceRevision = live.preferenceRevision),
            withdrawn.copy(installation = 23L),
            withdrawn.copy(ownerAttachment = 18L),
            withdrawn.copy(runId = "run-b"),
            withdrawn.copy(activeConfigurationGeneration = 2L),
            withdrawn.copy(activeNetworkId = "fedcba9876543211"),
        )) {
            bridge.runtimeState.value = stale
            assertEquals(PortForwardPhase.Stopping, reopened.loadSummary().effectivePhase)
            assertFalse(reopened.summaryFlow.value.active.active)
        }
        bridge.runtimeState.value = withdrawn
        assertEquals(PortForwardPhase.Off, reopened.loadSummary().effectivePhase)
        bridge.runtimeState.value = live
        assertEquals(PortForwardPhase.Off, open().loadSummary().effectivePhase)
    }

    @Test
    fun newSelectionDuringOfflineDisableSurvivesAndIsNotMarkedStopping() = runTest {
        val dir = tempFolder.newFolder("adapter-race")
        val store = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(store)
        val adapter = HostedPortForwardingHostAdapter(
            RustTierPortDraftStore.inStorage(dir), store, bridge, StandardTestDispatcher(testScheduler),
            backgroundScope, withdrawalFile = dir.resolve("receipt"),
        )
        val rule = PortForwardRule(PortForwardProtocol.Tcp, 31022, targetPort = 22022)
        val enabled = adapter.saveConfig(PortForwardConfig(enabled = true, rules = listOf(rule))).getOrThrow()
        val old = bridge.runtimeState.value
        bridge.runtimeState.value = HostedPortForwardingRuntimeSnapshot()
        bridge.beforeDisable = {
            val preference = store.load()
            val desired = preference.desired!!
            store.enable(preference, desired.network, desired.configurationGeneration, "10.244.4.11")
        }
        assertTrue(adapter.saveConfig(enabled.config.copy(enabled = false)).isFailure)
        assertEquals(1, bridge.disableCalls)
        bridge.runtimeState.value = old.copy(
            readback = HostedPortControlReadback(HostedPortControlState.Withdrawn, 1L, null),
        )
        val saved = adapter.loadSummary()
        assertTrue(saved.config.enabled)
        assertEquals("10.244.4.11", saved.config.entranceAddress)
        assertEquals(PortForwardPhase.Waiting, saved.effectivePhase)
    }

    @Test
    fun oldDisableAndApplyCannotReplaceANewerPreference() = runTest {
        val dir = tempFolder.newFolder("adapter-revision")
        val draftStore = RustTierPortDraftStore.inStorage(dir)
        val prefStore = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(prefStore)
        val adapter = HostedPortForwardingHostAdapter(
            draftStore, prefStore, bridge, StandardTestDispatcher(testScheduler), backgroundScope,
        )
        val rule = PortForwardRule(PortForwardProtocol.Tcp, 31022, targetPort = 22022)
        val old = adapter.saveConfig(PortForwardConfig(enabled = true, rules = listOf(rule))).getOrThrow()
        val preference = prefStore.load()
        val selected = preference.desired!!
        prefStore.enable(preference, selected.network, selected.configurationGeneration, "10.244.4.11")
        val stale = old.config.copy(enabled = false, rules = listOf(rule.copy(label = "stale")))
        assertTrue(adapter.saveConfig(stale).isFailure)
        assertEquals(0, bridge.disableCalls)
        assertEquals("10.244.4.11", prefStore.load().desired?.entrance)
        assertEquals("", draftStore.load().rules.single().label)
        val waiting = adapter.loadSummary()
        assertEquals(PortForwardPhase.Waiting, waiting.effectivePhase)
        assertFalse(waiting.active.active)
        assertEquals(0, waiting.active.activeListeners)
        assertTrue(waiting.active.boundEndpoints.isEmpty())
        prefStore.disable(prefStore.load())
        assertTrue(adapter.reapply().isFailure)
        assertTrue(adapter.saveConfig(waiting.config).isFailure)
        assertEquals(1, bridge.enableCalls)
        assertNull(prefStore.load().desired)
    }

    @Test
    fun rejectsStaleDraftGenerationAndPublishesSavedDraftWhenEnableFails() = runTest {
        val dir = tempFolder.newFolder("adapter-conflict")
        val draftStore = RustTierPortDraftStore.inStorage(dir)
        val prefStore = HostedPortPreferenceStore.inStorage(dir)
        val bridge = FakeBridge(prefStore)
        val adapter = HostedPortForwardingHostAdapter(
            draftStore = draftStore,
            preferenceStore = prefStore,
            bridge = bridge,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scope = backgroundScope,
        )

        val initial = adapter.loadSummary()
        val ruleA = PortForwardRule(PortForwardProtocol.Tcp, 31022, null, "127.0.0.1", 22022, label = "A")
        val ruleB = PortForwardRule(PortForwardProtocol.Tcp, 31023, null, "127.0.0.1", 22023, label = "B")

        // Concurrent write advances generation from 1 to 2 behind editor's back.
        val currentDrafts = draftStore.load()
        draftStore.save(currentDrafts, listOf(HostedPortForwardingMapper.toDraft(ruleA)!!), "")

        val conflict = adapter.saveConfig(initial.config.copy(enabled = false, rules = listOf(ruleB)))
        assertTrue(conflict.isFailure)
        assertEquals("A", draftStore.load().rules.single().label)

        // Rule save succeeds while enable fails -> summaryFlow still reflects the newly saved draft.
        val fresh = adapter.loadSummary()
        bridge.failEnableWith = "stale_owner"
        val saveThenFail = adapter.saveConfig(fresh.config.copy(enabled = true, rules = listOf(ruleB)))
        assertTrue(saveThenFail.isFailure)
        assertEquals("B", adapter.summaryFlow.value.config.rules.single().label)
    }
}
