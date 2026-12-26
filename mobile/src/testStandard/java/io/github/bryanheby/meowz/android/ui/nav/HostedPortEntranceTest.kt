package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.rusttier.android.HostedPortPreferenceStore
import org.rusttier.android.RustTierPortDraftStore
import org.rusttier.android.sdkui.HostedPortForwardingHostAdapter
import org.rusttier.android.sdkui.HostedPortForwardingRuntimeBridge
import org.rusttier.android.sdkui.HostedPortForwardingRuntimeSnapshot
import org.rusttier.android.sdkui.HostedPortRuntimeOwner
import org.rusttier.android.ui.PortForwardRule

/** Exercise the bundled SDK with the same separate edits as the address chip and switch. */
class HostedPortEntranceTest {
    @get:Rule val storage = TemporaryFolder()

    private val addresses = listOf("192.0.2.10", "192.0.2.11")
    private val rule = PortForwardRule(listenPort = 31022, targetAddress = "127.0.0.1", targetPort = 30022)
    private data class Request(val generation: Long, val address: String?, val revision: Long)

    private inner class Fixture(scope: TestScope) : HostedPortForwardingRuntimeBridge {
        val drafts = RustTierPortDraftStore.inStorage(storage.root)
        val preferences = HostedPortPreferenceStore.inStorage(storage.root)
        val calls = mutableListOf<Request>()
        override val currentOwner = MutableStateFlow<HostedPortRuntimeOwner?>(HostedPortRuntimeOwner("vpn", 1, 1))
        override val runtimeState = MutableStateFlow(
            HostedPortForwardingRuntimeSnapshot(
                owner = currentOwner.value,
                preferenceRevision = preferences.load().revision,
                activeNetworkId = "fedcba9876543210",
                availableEntrances = addresses,
            ),
        )
        val adapter = HostedPortForwardingHostAdapter(
            drafts, preferences, this, StandardTestDispatcher(scope.testScheduler), scope.backgroundScope,
        )

        override suspend fun enablePersistent(
            configurationGeneration: Long, entrance: String?, expectedPreferenceRevision: Long,
        ): String {
            calls += Request(configurationGeneration, entrance, expectedPreferenceRevision)
            // Stop at the host boundary. Never issue a socket request or fabricate Applied.
            return "select_signed_address"
        }

        override suspend fun disablePersistent(expectedPreferenceRevision: Long): String = error("Already off")

        suspend fun saveRule() = adapter.saveConfig(
            adapter.loadSummary().config.copy(enabled = false, rules = listOf(rule)),
        ).getOrThrow().config
    }

    @Test fun disabledSelectionSurvivesRefreshAndRuleEditUntilSeparateEnable() = runTest {
        val host = Fixture(this)
        val original = host.preferences.load()
        val saved = host.saveRule()
        val adapter = host.adapter
        adapter.saveConfig(saved.copy(entranceAddress = addresses[1])).getOrThrow()
        val selected = adapter.loadSummary().config
        assertEquals(addresses[1], selected.entranceAddress)
        val edited = adapter.saveConfig(selected.copy(rules = listOf(rule.copy(listenPort = 31023)))).getOrThrow()
        assertEquals(addresses[1], edited.config.entranceAddress)
        assertFalse(edited.config.enabled)
        assertTrue(host.calls.isEmpty())
        assertEquals(original, host.preferences.load())
        assertTrue(adapter.saveConfig(edited.config.copy(enabled = true)).isFailure)
        assertEquals(Request(host.drafts.load().generation, addresses[1], original.revision), host.calls.single())
        assertFalse(adapter.loadSummary().config.enabled)
    }

    @Test fun missingChoiceAndPreviousServiceInstanceCannotStartForwarding() = runTest {
        val host = Fixture(this)
        val saved = host.saveRule()
        val adapter = host.adapter
        assertTrue(adapter.saveConfig(saved.copy(enabled = true)).isFailure)
        val previous = adapter.saveConfig(saved.copy(entranceAddress = addresses[1])).getOrThrow().config
        val replacement = HostedPortRuntimeOwner("vpn-restarted", 1, 1)
        host.currentOwner.value = replacement
        host.runtimeState.value = host.runtimeState.value.copy(owner = replacement)
        assertNull(adapter.loadSummary().config.entranceAddress)
        assertTrue(adapter.saveConfig(previous.copy(enabled = true)).isFailure)
        assertTrue(host.calls.isEmpty())
        assertNull(host.preferences.load().desired)
    }
}
