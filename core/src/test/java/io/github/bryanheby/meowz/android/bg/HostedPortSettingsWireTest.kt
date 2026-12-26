package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.PortDraftSnapshot

class HostedPortSettingsWireTest {
    private val withdrawals = HostedPortWithdrawals()
    private var draft = PortDraftSnapshot(1L, emptyList())
    private var current = true
    private var state = HostedPortControlReadback(HostedPortControlState.Applied, 7L)
    private val queries = mutableListOf<Long>()

    private fun snapshot(owner: Long = 3L, installed: Long = 5L, duringOldRead: () -> Unit = {}) =
        currentHostedPortSettings(
            owner, installed, { current }, { draft },
            read = { _, configuration ->
                queries.add(configuration)
                if (configuration == 1L) {
                    duringOldRead()
                    state
                } else HostedPortControlReadback()
            },
            withdrawals = withdrawals,
        )

    @Test fun editingThenDisablingCanOnlyConfirmTheInstalledAttemptsWithdrawal() {
        assertEquals("Applied", snapshot().getString("state"))
        draft = draft.copy(generation = 2)
        assertEquals("Disabled", snapshot().getString("state"))
        state = HostedPortControlReadback(HostedPortControlState.Withdrawn, 8L)
        assertEquals("Disabled", snapshot().getString("state"))
        state = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        val withdrawn = snapshot()
        assertEquals("Withdrawn", withdrawn.getString("state"))
        assertEquals(1L, withdrawn.getJSONObject("observation").getLong("configurationGeneration"))
        assertEquals(7L, withdrawn.getJSONObject("observation").getLong("authorizationGeneration"))
    }

    @Test fun differentOwnersAndInstallationsDoNotQueryPreviousConfiguration() {
        snapshot()
        queries.clear()
        draft = draft.copy(generation = 2)
        state = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        assertEquals("Disabled", snapshot(owner = 4).getString("state"))
        assertEquals("Disabled", snapshot(installed = 6).getString("state"))
        assertEquals(listOf(2L, 2L), queries)
    }

    @Test fun readerOrDraftChangesDuringFinalReadDiscardTheReceipt() {
        snapshot()
        draft = draft.copy(generation = 2)
        state = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        val changed = snapshot { draft = draft.copy(generation = 3) }
        assertEquals("Disabled", changed.getString("state"))
        assertEquals(3L, changed.getJSONObject("observation").getLong("configurationGeneration"))
        val lost = snapshot { current = false }
        assertEquals("Disabled", lost.getString("state"))
        assertFalse(lost.getBoolean("installationObserved"))
    }
}
