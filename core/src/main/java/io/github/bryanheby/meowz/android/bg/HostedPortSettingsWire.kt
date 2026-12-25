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

/** The same-UID binder checks the saved configuration before and after an active native read. */
internal fun currentHostedPortSettings(
    owner: Long,
    installed: Long?,
    currentReader: () -> Boolean,
    load: () -> PortDraftSnapshot,
    read: (installation: Long, configuration: Long) -> HostedPortControlReadback,
    interfaceName: String? = null,
): JSONObject {
    if (installed == null || !currentReader()) return hostedPortSettingsWire(owner, null, null, HostedPortControlReadback())
    fun saved() = try {
        load()
    } catch (_: IOException) {
        null
    }
    val before = saved()
    val state = before?.let { read(installed, it.generation) } ?: HostedPortControlReadback()
    val after = if (state.state == HostedPortControlState.Disabled) before else saved()
    val current = currentReader()
    return hostedPortSettingsWire(
        owner,
        installed.takeIf { current },
        after?.generation,
        state.takeIf { current && before == after } ?: HostedPortControlReadback(),
        interfaceName = interfaceName.takeIf { current },
    )
}

internal fun readHostedSnapshotForCaller(
    callerUid: Int,
    serviceUid: Int,
    serviceAvailable: Boolean,
    read: () -> String?,
): String? = if (callerUid == serviceUid && serviceAvailable) read() else null
