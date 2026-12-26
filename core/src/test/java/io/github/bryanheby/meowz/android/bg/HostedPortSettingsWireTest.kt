package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.HostedPortPreferenceStore

/** Exercises the production Binder serializer and the SDK preference CAS, with no sockets. */
class HostedPortSettingsWireTest {
    @get:Rule val temp = TemporaryFolder()
    private val preferences by lazy { HostedPortPreferenceStore.inStorage(temp.newFolder()) }
    private val network = 0xfedcba9876543210UL.toLong()
    private val bindings = HostedPortBindings("run-A", 3, network)
    private var current = true
    private var answer = HostedPortControlReadback(HostedPortControlState.Applied, 7L, activeListeners = 2)
    private val queries = mutableListOf<Pair<Long, Long>>()

    private suspend fun attach() = assertTrue(bindings.attach(5, { true }, { current }))

    private suspend fun install(configuration: Long = 1L): Long {
        val result = bindings.attempt(5L, configuration, "192.0.2.11", preferences::load, { _, _ -> answer }) {
            check(preferences.enable(preferences.load(), network, configuration, "192.0.2.11") is
                HostedPortPreferenceStore.WriteResult.Saved)
            null
        }
        assertNull(result)
        return checkNotNull(bindings.installation(5))
    }

    private fun snapshot(tun: Long = 5L, duringRead: () -> Unit = {}) =
        bindings.snapshot(tun, { current }, preferences::load, { installation, configuration ->
            queries.add(installation to configuration)
            duringRead()
            answer
        }, "tun0")

    private fun JSONObject.scope() = getJSONObject("observation")

    @Test fun editingThenDisablingCanOnlyConfirmTheInstalledAttemptsWithdrawal() = runBlocking {
        attach()
        val serial = install()
        val active = checkNotNull(snapshot())
        assertEquals("Applied", active.getString("state"))
        assertEquals(2, active.getInt("activeListeners"))
        assertEquals("192.0.2.11", active.getString("entrance"))
        assertEquals(1L, active.scope().getLong("preferenceRevision"))
        assertEquals(serial, active.scope().getLong("listenerGeneration"))
        // A subsequent draft cannot alter the runtime's query, identity or count.
        assertEquals(1L, checkNotNull(snapshot()).scope().getLong("configurationGeneration"))
        assertEquals(listOf(serial to 1L, serial to 1L), queries)
        preferences.disable(preferences.load())
        assertNull(snapshot()) // An active response cannot follow the saved Off.
        answer = HostedPortControlReadback(HostedPortControlState.Withdrawn, 8L)
        assertNull(snapshot())
        answer = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        val retired = checkNotNull(snapshot())
        assertTrue(retired.getBoolean("retirementConfirmed"))
        assertEquals(2L, retired.scope().getLong("preferenceRevision"))
        assertEquals(serial, retired.scope().getLong("listenerGeneration"))
    }

    @Test fun changedDraftCanObservePendingCleanupOnlyForThePreviousAuthorization() = runBlocking {
        attach()
        install()
        preferences.disable(preferences.load())
        answer = HostedPortControlReadback(HostedPortControlState.WithdrawalPending, 8L)
        assertNull(snapshot())
        answer = HostedPortControlReadback(HostedPortControlState.WithdrawalPending, 7L)
        val cleanup = checkNotNull(snapshot())
        assertEquals("WithdrawalPending", cleanup.getString("state"))
        assertFalse(cleanup.getBoolean("retirementConfirmed"))
        answer = HostedPortControlReadback()
        assertNull(snapshot()) // empty SDK read does not settle a known attempt
    }

    @Test fun differentOwnersAndInstallationsDoNotQueryPreviousConfiguration() = runBlocking {
        attach()
        val first = install()
        assertFalse(bindings.matches(5, "run-B", first))
        assertFalse(bindings.matches(6, "run-A", first))
        assertNull(snapshot(6))
        assertTrue(queries.isEmpty())
        preferences.disable(preferences.load())
        answer = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        assertTrue(checkNotNull(snapshot()).getBoolean("retirementConfirmed"))
        answer = HostedPortControlReadback(HostedPortControlState.Applied, 7L, activeListeners = 1)
        val next = install()
        assertTrue(next > first)
        assertFalse(bindings.matches(5, "run-A", first))
        assertTrue(bindings.matches(5, "run-A", next))
        assertEquals(1, checkNotNull(snapshot()).getInt("activeListeners"))
        assertEquals(next to 1L, queries.last())
    }

    @Test fun readerOrPreferenceChangesDuringFinalReadDiscardTheReceipt() = runBlocking {
        attach()
        install()
        assertNull(snapshot { preferences.disable(preferences.load()) })
        answer = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        assertNull(snapshot { current = false })
    }

    @Test fun coldSavedOffNeedsAnExplicitDrainAndAnUnchangedReader() = runBlocking {
        preferences.enable(preferences.load(), network, 1)
        preferences.disable(preferences.load())
        assertFalse(bindings.attach(5, { false }, { true }))
        assertNull(snapshot())
        assertFalse(bindings.attach(5, { true }, { false }))
        assertNull(snapshot())
        attach()
        val idle = checkNotNull(snapshot())
        assertTrue(idle.getBoolean("retirementConfirmed"))
        assertEquals(2L, idle.scope().getLong("preferenceRevision"))
        assertTrue(queries.isEmpty())
    }

    @Test fun rejectedStartKeepsTheCurrentAttempt() = runBlocking {
        attach()
        val first = install()
        val result = bindings.attempt(5, 2, null, preferences::load,
            { _, _ -> HostedPortControlReadback() }) { "request_pending" }
        assertEquals("request_pending", result)
        assertEquals(first, bindings.installation(5))
        assertEquals(first, checkNotNull(snapshot()).scope().getLong("listenerGeneration"))
    }

    @Test fun offWhileResumeIsQueuedNeedsANewDrainBeforeBecomingIdle() = runBlocking {
        suspend fun race(drained: Boolean): String? {
            attach()
            preferences.enable(preferences.load(), network, 1)
            return bindings.attempt(5, 1, null, preferences::load,
                { _, _ -> HostedPortControlReadback() }, confirmIdle = { drained }) {
                preferences.disable(preferences.load())
                null // the SDK worker did not allocate an attempt
            }
        }
        assertEquals("binding_unconfirmed", race(false))
        assertNull(snapshot())
        assertNull(race(true))
        val idle = checkNotNull(snapshot())
        assertEquals("Disabled", idle.getString("state"))
        assertTrue(idle.getBoolean("retirementConfirmed"))
        assertEquals(4L, idle.scope().getLong("preferenceRevision"))
    }

    @Test fun staleOffCannotSettleANewAttemptOrAnotherPreferenceRevision() = runBlocking {
        attach()
        val active = checkNotNull(bindings.installation(5))
        val result = bindings.attempt(5, 1, "192.0.2.11", preferences::load, { _, _ -> answer }) {
            assertFalse(bindings.matches(5, "run-A", active))
            assertNull(snapshot())
            preferences.enable(preferences.load(), network, 1, "192.0.2.11")
            null
        }
        assertNull(result)
        preferences.disable(preferences.load())
        preferences.enable(preferences.load(), network, 1, "192.0.2.11")
        preferences.disable(preferences.load())
        answer = HostedPortControlReadback(HostedPortControlState.Withdrawn, 7L)
        assertNull(snapshot())
    }
}
