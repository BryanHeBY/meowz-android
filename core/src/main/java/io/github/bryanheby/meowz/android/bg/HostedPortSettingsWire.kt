package io.github.bryanheby.meowz.android.bg

import org.rusttier.android.PortDraftSnapshot
import java.io.IOException
import org.json.JSONObject
import org.rusttier.android.HostedPortControlReadback
import org.rusttier.android.HostedPortControlState

/** Serialize the host's read-only evidence; SDK eligibility or a write to disk cannot create it. */
internal fun hostedPortSettingsWire(
    ownerGeneration: Long,
    installedSequence: Long?,
    configurationGeneration: Long?,
    readback: HostedPortControlReadback,
    interfaceName: String? = null,
): JSONObject {
    val observation = installedSequence?.let {
        JSONObject().put("ownerAttachment", ownerGeneration).put("ownerSelectionGeneration", ownerGeneration)
            .put("ownerPhysicalEpoch", ownerGeneration).put("ownerInstallationSequence", it)
            .put("configurationGeneration", configurationGeneration)
            .put("authorizationGeneration", readback.authorizationGeneration)
    }
    val state = readback.state.takeIf {
        observation != null && (configurationGeneration ?: 0) > 0 && (readback.authorizationGeneration ?: 0) > 0
    } ?: HostedPortControlState.Disabled
    return JSONObject().put("version", 1).put("state", state.name)
        .put("installationObserved", observation != null).put("observation", observation)
        .put("interfaceName", interfaceName.takeIf { observation != null })
        .put("issue", readback.issue)
}

/** Editing drafts does not replace an installed listener. Remember its scope, never its state. */
internal class HostedPortWithdrawals {
    data class Scope(val owner: Long, val installation: Long, val configuration: Long, val authorization: Long)

    @Volatile private var last: Scope? = null

    @Synchronized
    fun observe(owner: Long, installation: Long, configuration: Long, state: HostedPortControlReadback) {
        val authorization = state.authorizationGeneration?.takeIf { it > 0L } ?: return
        if (configuration <= 0L || state.state == HostedPortControlState.Disabled) return
        val previous = last
        if (previous != null && previous.owner == owner && (
                previous.installation > installation ||
                    previous.installation == installation && previous.configuration > configuration
                )
        ) return
        last = Scope(owner, installation, configuration, authorization)
    }

    fun previous(owner: Long, installed: Long, draft: Long): Scope? = last?.takeIf {
        it.owner == owner && it.installation == installed && it.configuration != draft
    }
}

/** The same-UID binder checks the saved configuration before and after an active native read. */
internal fun currentHostedPortSettings(
    owner: Long,
    installed: Long?,
    currentReader: () -> Boolean,
    load: () -> PortDraftSnapshot,
    read: (installation: Long, configuration: Long) -> HostedPortControlReadback,
    interfaceName: String? = null,
    withdrawals: HostedPortWithdrawals? = null,
): JSONObject {
    if (installed == null || !currentReader()) return hostedPortSettingsWire(owner, null, null, HostedPortControlReadback())
    fun saved() = try {
        load()
    } catch (_: IOException) {
        null
    }
    val before = saved()
    val primary = before?.let { read(installed, it.generation) } ?: HostedPortControlReadback()
    // The SDK returns an empty Disabled read for another configuration. A second,
    // live read may confirm withdrawal, but cannot certify an older draft as active.
    val prior = if (before != null && primary == HostedPortControlReadback() && currentReader()) {
        withdrawals?.previous(owner, installed, before.generation)
    } else null
    val withdrawn = prior?.let { scope ->
        read(installed, scope.configuration).takeIf {
            it.state == HostedPortControlState.Withdrawn && it.authorizationGeneration == scope.authorization
        }
    }
    val state = withdrawn ?: primary
    val after = if (state.state == HostedPortControlState.Disabled) before else saved()
    val current = currentReader()
    val confirmed = current && before != null && before == after
    if (confirmed && withdrawn == null) withdrawals?.observe(owner, installed, before.generation, primary)
    return hostedPortSettingsWire(
        owner,
        installed.takeIf { current },
        prior?.configuration?.takeIf { confirmed && withdrawn != null } ?: after?.generation,
        state.takeIf { confirmed } ?: HostedPortControlReadback(),
        interfaceName = interfaceName.takeIf { current },
    )
}

internal fun readHostedSnapshotForCaller(
    callerUid: Int,
    serviceUid: Int,
    serviceAvailable: Boolean,
    read: () -> String?,
): String? = if (callerUid == serviceUid && serviceAvailable) read() else null
