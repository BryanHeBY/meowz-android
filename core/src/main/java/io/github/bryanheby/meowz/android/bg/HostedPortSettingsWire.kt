package io.github.bryanheby.meowz.android.bg

import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState
import org.rusttier.android.HostedPortPreferenceStore

/**
 * The Android TUN may outlive many listener installations. Use a distinct SDK
 * sequence for each attempt, including a failed attempt on the same draft.
 * No packet, route or SDK credentials cross the Binder.
 */
internal class HostedPortBindings(
    private val runId: String,
    private val owner: Long,
    private val network: Long,
) {
    private val serial = AtomicLong()
    private data class Scope(
        val tun: Long,
        val listener: Long,
        val configuration: Long? = null,
        val authorization: Long? = null,
        val entrance: String? = null,
        val preference: HostedPortPreferenceStore.Snapshot? = null,
    )
    @Volatile private var current: Scope? = null

    // Called after both the old control and the new control have acknowledged
    // awaitRetirement. A default Disabled read on its own is never sufficient.
    suspend fun attach(
        tun: Long,
        drained: suspend () -> Boolean,
        stillInstalled: () -> Boolean,
    ): Boolean {
        if (!drained() || !stillInstalled()) return false
        current = Scope(tun, serial.incrementAndGet())
        return true
    }

    fun installation(tun: Long?) = current?.takeIf { it.tun == tun }?.listener

    fun matches(tun: Long, runtime: String?, listener: Long?) =
        runtime == runId && listener != null && installation(tun) == listener

    /**
     * Starts and resumes are serialized by the service. The SDK owns permission
     * checks and persistence. A refused command can leave a previous listener
     * intact, so publish only if the SDK actually allocated this attempt.
     */
    suspend fun attempt(
        tun: Long,
        configuration: Long,
        entrance: String?,
        preferences: () -> HostedPortPreferenceStore.Snapshot,
        read: (Long, Long) -> HostedPortControlReadback,
        confirmIdle: suspend () -> Boolean = { false },
        start: suspend (Long) -> String?,
    ): String? {
        val before = current?.takeIf { it.tun == tun } ?: return "stale_owner"
        val next = serial.incrementAndGet()
        // A Binder poll can run while the SDK is preparing the relay. In
        // particular the prior idle receipt must not acknowledge an Off that
        // arrived in the middle of this new attempt.
        current = null
        val issue = start(next)
        if (serial.get() != next) return "stale_owner"
        val authorization = read(next, configuration).authorizationGeneration
        if (authorization == null || authorization <= 0) {
            if (issue != null) {
                current = before // refused before allocating an attempt
                return issue
            }
            // resumePersistent can finish successfully without allocating if
            // Off won while its worker was queued. An empty readback alone is
            // ambiguous. Only restore an idle binding after a fresh SDK drain,
            // with the same saved Off and no newer attempt.
            val off = preferences()
            if (before.configuration == null && off.issue == null && off.desired == null &&
                confirmIdle() && off == preferences() && serial.get() == next
            ) {
                current = Scope(tun, next)
                return null
            }
            return "binding_unconfirmed"
        }
        val saved = preferences()
        current = Scope(tun, next, configuration, authorization, entrance, saved)
        return issue
    }

    fun snapshot(
        installed: Long?,
        currentReader: () -> Boolean,
        preferences: () -> HostedPortPreferenceStore.Snapshot,
        read: (Long, Long) -> HostedPortControlReadback,
        interfaceName: String?,
    ): JSONObject? {
        val scope = current?.takeIf { it.tun == installed && currentReader() } ?: return null
        val before = preferences().takeIf { it.issue == null } ?: return null
        // Query the installed configuration even when the editor has moved on.
        // Use the SDK count, never count the new draft and label it as active.
        val answer = scope.configuration?.let { read(scope.listener, it) }
        if (current !== scope || before != preferences() || !currentReader()) return null
        if (answer != null && answer.authorizationGeneration != scope.authorization) return null
        val readback = answer ?: HostedPortControlReadback(
            state = HostedPortControlState.Disabled,
            retirementConfirmed = before.desired == null, // attach() confirmed an empty, drained controller
        )
        // A genuine cleanup report may belong to an earlier On revision. It is
        // the only state allowed to follow that attempt into the saved Off.
        val cleanup = readback.retirementConfirmed || readback.state == HostedPortControlState.WithdrawalPending
        if (answer != null) {
            val saved = scope.preference ?: return null
            if (saved.issue != null) return null
            val stopped = saved.desired != null && before.desired == null && before.revision == saved.revision + 1
            if (before != saved && !(cleanup && stopped)) return null
            if (!cleanup) {
                val desired = saved.desired ?: return null
                if (!desired.matches(network, scope.configuration ?: return null) ||
                    (desired.entrance != null && desired.entrance != scope.entrance)
                ) return null
            }
        }
        val observation = JSONObject()
            .put("ownerAttachment", owner).put("ownerSelectionGeneration", owner)
            .put("ownerPhysicalEpoch", owner).put("ownerInstallationSequence", scope.tun)
            .put("runtimeInstance", runId).put("listenerGeneration", scope.listener)
            .put("preferenceRevision", before.revision)
            .put("configurationGeneration", scope.configuration)
            .put("authorizationGeneration", readback.authorizationGeneration)
        return JSONObject().put("version", 2).put("state", readback.state.name)
            .put("installationObserved", true).put("observation", observation)
            .put("interfaceName", interfaceName).put("entrance", scope.entrance)
            .put("activeListeners", readback.activeListeners)
            .put("retirementConfirmed", readback.retirementConfirmed)
            .put("issue", readback.issue)
    }
}

internal fun readHostedSnapshotForCaller(
    callerUid: Int,
    serviceUid: Int,
    serviceAvailable: Boolean,
    read: () -> String?,
): String? = if (callerUid == serviceUid && serviceAvailable) read() else null
