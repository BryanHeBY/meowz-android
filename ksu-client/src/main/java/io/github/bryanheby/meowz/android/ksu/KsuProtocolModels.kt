package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.aidl.ByteTotals
import io.github.bryanheby.meowz.android.aidl.SessionStats
import io.github.bryanheby.meowz.android.aidl.TrafficStats
import io.github.bryanheby.meowz.android.aidl.VpnTunAddresses
import io.github.bryanheby.meowz.android.contract.KsuCapabilitiesSnapshot
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuLanInterface
import io.github.bryanheby.meowz.android.contract.KsuLanPolicy
import io.github.bryanheby.meowz.android.contract.KsuLanSelection
import io.github.bryanheby.meowz.android.contract.KsuLanSnapshot
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.contract.KsuStartupPhase
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.diagnostics.FaultEvent
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.diagnostics.FaultProcess
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppMode
import io.github.bryanheby.meowz.android.repo.SubscriptionRefresh
import io.github.bryanheby.meowz.android.repo.TrafficTotals
import io.github.bryanheby.meowz.android.subscription.AutoUpdateSchedule
import io.github.bryanheby.meowz.android.subscription.SubscriptionUserInfo
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import kotlinx.serialization.Serializable

@Serializable
data class KsuErrorBody(
    val error: String = "internal",
    val message: String = "",
    val code: String? = null,
)

@Serializable
data class KsuOkResponse(val ok: Boolean = true)

@Serializable
data class KsuPingResponse(
    val ok: Boolean = false,
    val pid: Int = 0,
    val daemonVersion: String = "",
    val engineVersion: String = "",
    val protocolVersion: Int = 1,
    val allowAppManage: Boolean = true,
)

@Serializable
data class KsuActualPortsDto(
    val mixedPort: Int = 0,
    val tproxyPort: Int = 7893,
)

@Serializable
data class KsuTunAddressesDto(
    val ipv4Cidr: String,
    val ipv6Cidr: String? = null,
) {
    fun toModel(): VpnTunAddresses = VpnTunAddresses(ipv4Cidr, ipv6Cidr)
}

@Serializable
data class KsuRuntimeDto(
    val state: String = "stopped",
    val runId: String? = null,
    val profileId: Long? = null,
    val profileName: String = "",
    val desiredMode: String = KsuProxyMode.TPROXY.wire,
    val actualMode: String? = null,
    val actualFirewallV4: String? = null,
    val actualFirewallV6: String? = null,
    val actualPorts: KsuActualPortsDto = KsuActualPortsDto(),
    val mixedListener: io.github.bryanheby.meowz.android.contract.MixedListenerStatus? = null,
    val systemProxyApplied: Boolean = false,
    val tunAddresses: KsuTunAddressesDto? = null,
    val lastError: String? = null,
    val lastErrorCode: String? = null,
    val pendingCleanup: List<String> = emptyList(),
    val startupPhase: String = "",
    val retryAttempt: Int = 0,
    val retryInSeconds: Int = 0,
    // A missing field denotes a legacy daemon. An empty array means the daemon
    // supports scoped LAN access but has no current interfaces to report.
    val lanInterfaces: List<KsuLanInterface>? = null,
) {
    fun toServiceState(): ServiceState = when (state.lowercase()) {
        "idle" -> ServiceState.Idle
        "connecting" -> ServiceState.Connecting
        "connected" -> ServiceState.Connected
        "stopping" -> ServiceState.Stopping
        "stopped" -> ServiceState.Stopped
        else -> ServiceState.Stopped
    }

    // A stale retry counter must never make a connected or stopped engine cancellable.
    fun startup(): KsuStartupPhase = when (toServiceState()) {
        ServiceState.Connecting -> when (startupPhase) {
            "waiting_network" -> KsuStartupPhase.WAITING_NETWORK
            "retrying" -> KsuStartupPhase.RETRYING
            else -> KsuStartupPhase.NONE
        }
        ServiceState.Stopped -> when (startupPhase) {
            "failed" -> KsuStartupPhase.FAILED
            "recovery_blocked" -> KsuStartupPhase.RECOVERY_BLOCKED
            else -> KsuStartupPhase.NONE
        }
        else -> KsuStartupPhase.NONE
    }

    // New daemons send a stable code. Never render their diagnostic text in
    // the shared VPN error strip, particularly during a recoverable retry.
    fun legacyError(): String? = lastError.takeIf { startupPhase.isBlank() }

    fun commandError(): String? = when (startup()) {
        KsuStartupPhase.FAILED, KsuStartupPhase.RECOVERY_BLOCKED -> "startup_failed"
        else -> legacyError()
    }
}

@Serializable
data class KsuCapabilitiesDto(
    val tproxyV4: Boolean = false,
    val tproxyV6: Boolean = false,
    val firewallV4Backend: String? = null,
    val firewallV6Backend: String? = null,
    val tunSupported: Boolean = false,
    val diagnostics: List<String> = emptyList(),
) {
    fun toModel(): KsuCapabilitiesSnapshot = KsuCapabilitiesSnapshot(
        tproxyV4 = tproxyV4,
        tproxyV6 = tproxyV6,
        firewallV4Backend = firewallV4Backend,
        firewallV6Backend = firewallV6Backend,
        tunSupported = tunSupported,
        diagnostics = diagnostics,
    )
}

@Serializable
data class KsuPerAppDto(
    val mode: String = PerAppMode.Proxy.key,
    val packages: List<String> = emptyList(),
) {
    fun toModel(): PerAppConfig = PerAppConfig(
        mode = PerAppMode.from(mode) ?: PerAppMode.Proxy,
        packages = packages.toSet(),
    )

    companion object {
        fun from(config: PerAppConfig): KsuPerAppDto =
            KsuPerAppDto(mode = config.mode.key, packages = config.packages.sorted())
    }
}

@Serializable
data class KsuTunPlanDto(
    val ipv4Subnet: String,
    val ipv6Subnet: String,
)

@Serializable
data class KsuSettingsDto(
    val mode: String = KsuProxyMode.TPROXY.wire,
    val systemProxyAutoSet: Boolean = false,
    val mixedPort: Int? = null,
    val tproxyPort: Int = 7893,
    val allowLan: Boolean = false,
    val lanInterfaces: List<KsuLanSelection> = emptyList(),
    val forwardEnabled: Boolean = false,
    val forwardInterfaces: List<KsuLanSelection> = emptyList(),
    val routeMode: String? = null,
    val perApp: KsuPerAppDto = KsuPerAppDto(),
    val tunAddressPlan: KsuTunPlanDto? = null,
    val startOnBoot: Boolean = false,
    val inheritMixedPort: Boolean? = null,
)

@Serializable
data class KsuTrafficSummaryDto(
    val txRate: Long = 0,
    val rxRate: Long = 0,
    val txTotal: Long = 0,
    val rxTotal: Long = 0,
) {
    fun toModel(): TrafficStats = TrafficStats(txRate, rxRate, txTotal, rxTotal)
}

@Serializable
data class KsuSessionStatsDto(
    val startedAt: Long = 0,
    val wifiEthernet: ByteTotals = ByteTotals(),
    val cellular: ByteTotals = ByteTotals(),
    val other: ByteTotals = ByteTotals(),
) {
    fun toModel(): SessionStats = SessionStats(startedAt, wifiEthernet, cellular, other)
}

@Serializable
data class KsuStatusResponse(
    val daemonVersion: String = "",
    val engineVersion: String = "",
    val pid: Int? = null,
    val allowAppManage: Boolean = true,
    val revision: Long = 0,
    val runtime: KsuRuntimeDto = KsuRuntimeDto(),
    val capabilities: KsuCapabilitiesDto = KsuCapabilitiesDto(),
    val settings: KsuSettingsDto = KsuSettingsDto(),
    val traffic: KsuTrafficSummaryDto = KsuTrafficSummaryDto(),
    val sessionStats: KsuSessionStatsDto? = null,
    val selectedProfileId: Long? = null,
    val applyError: String? = null,
) {
    fun toDaemonSnapshot(socketPath: String, binding: Long = 0): KsuDaemonSnapshot = KsuDaemonSnapshot(
        connectionStatus = KsuConnectionStatus.Connected,
        daemonVersion = daemonVersion,
        engineVersion = engineVersion,
        pid = pid,
        socketPath = socketPath,
        allowAppManage = allowAppManage,
        revision = revision,
        desiredMode = KsuProxyMode.fromWire(runtime.desiredMode),
        actualMode = runtime.actualMode?.let(KsuProxyMode::fromWire),
        actualFirewallV4 = runtime.actualFirewallV4,
        actualFirewallV6 = runtime.actualFirewallV6,
        mixedPort = runtime.actualPorts.mixedPort,
        tproxyPort = runtime.actualPorts.tproxyPort,
        systemProxyAutoSet = settings.systemProxyAutoSet,
        systemProxyApplied = runtime.systemProxyApplied,
        allowLan = settings.allowLan,
        lan = runtime.lanInterfaces?.let {
            KsuLanSnapshot(
                explicit = KsuLanPolicy(settings.allowLan, settings.lanInterfaces),
                forward = KsuLanPolicy(settings.forwardEnabled, settings.forwardInterfaces),
                interfaces = it,
                configuredMixedPort = runtime.mixedListener?.port ?: settings.mixedPort ?: 7895,
                binding = binding,
            )
        },
        capabilities = capabilities.toModel(),
        lastError = runtime.legacyError(),
        lastErrorCode = runtime.lastErrorCode,
        startupPhase = runtime.startup(),
        retryAttempt = if (runtime.startup().waiting) runtime.retryAttempt.coerceAtLeast(0) else 0,
        retryInSeconds = if (runtime.startup().waiting) runtime.retryInSeconds.coerceAtLeast(0) else 0,
        pendingCleanup = runtime.pendingCleanup,
        selectedProfileId = selectedProfileId,
        legacyMixedPort = settings.mixedPort.takeIf { settings.inheritMixedPort == false },
    )

    fun toVpnLifecycle(binding: Long, socketPath: String): VpnLifecycle = VpnLifecycle(
        state = runtime.toServiceState(),
        binding = binding,
        runId = runtime.runId,
        profileId = runtime.profileId,
        profileName = runtime.profileName,
        controller = null,
        tunAddresses = runtime.tunAddresses?.toModel(),
        mixedListener = runtime.mixedListener,
        unixSocketPath = socketPath,
    )
}

@Serializable
data class KsuSettingsPatch(
    val expectedRevision: Long? = null,
    val mode: String? = null,
    val systemProxyAutoSet: Boolean? = null,
    val mixedPort: Int? = null,
    val tproxyPort: Int? = null,
    // Old daemons interpret allowLan=true as a wildcard. Never send that key.
    val explicitEnabled: Boolean? = null,
    val lanInterfaces: List<KsuLanSelection>? = null,
    val forwardEnabled: Boolean? = null,
    val forwardInterfaces: List<KsuLanSelection>? = null,
    val routeMode: String? = null,
    val clearRouteMode: Boolean? = null,
    val perApp: KsuPerAppDto? = null,
    val tunAddressPlan: KsuTunPlanDto? = null,
    val startOnBoot: Boolean? = null,
    // Persistence only. Null omits the operation, "" restores the profile default.
    // Legacy routeMode/clearRouteMode also change the live tunnel.
    val nextRouteMode: String? = null,
)

@Serializable
data class KsuStartRuntimeRequest(val profileId: Long? = null)

@Serializable
data class KsuSubscriptionUserInfoDto(
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    val expire: Long = 0,
) {
    fun toModel(): SubscriptionUserInfo = SubscriptionUserInfo(upload, download, total, expire)
}

@Serializable
data class KsuProfileDto(
    val id: Long = 0,
    val name: String = "",
    val url: String = "",
    val yamlContent: String = "",
    val selected: Boolean = false,
    val lastUpdated: Long = 0,
    val tx: Long = 0,
    val rx: Long = 0,
    val selectedProxy: String = "",
    val yamlBackup: String = "",
    val userInfo: KsuSubscriptionUserInfoDto = KsuSubscriptionUserInfoDto(),
    val autoUpdate: Boolean = true,
    val updateIntervalHours: Int = AutoUpdateSchedule.DEFAULT_INTERVAL_HOURS,
    val appliedYaml: String = "",
) {
    fun toRecord(): ProfileRecord = ProfileRecord(
        id = id,
        name = name,
        url = url,
        yamlContent = yamlContent,
        selected = selected,
        lastUpdated = lastUpdated,
        tx = tx,
        rx = rx,
        selectedProxy = selectedProxy,
        yamlBackup = yamlBackup,
        userInfo = userInfo.toModel(),
        autoUpdate = autoUpdate,
        updateIntervalHours = updateIntervalHours,
        appliedYaml = appliedYaml,
    )
}

@Serializable
data class KsuProfilesResponse(val profiles: List<KsuProfileDto> = emptyList())

@Serializable
data class KsuAddSubscriptionRequest(
    val name: String,
    val url: String,
    val autoUpdate: Boolean = true,
    val updateIntervalHours: Int = AutoUpdateSchedule.DEFAULT_INTERVAL_HOURS,
)

@Serializable
data class KsuAddLocalRequest(val name: String, val yamlContent: String)

@Serializable
data class KsuUpdateProfileRequest(val name: String, val url: String)

@Serializable
data class KsuAutoUpdateRequest(val enabled: Boolean, val intervalHours: Int)

@Serializable
data class KsuDuplicateRequest(val name: String)

@Serializable
data class KsuRefreshRequest(val onlyIfUnedited: Boolean = false)

@Serializable
data class KsuRefreshResponse(
    val result: String = "Skipped",
    val profile: KsuProfileDto? = null,
    val outcome: String? = null,
) {
    fun toRefresh(): SubscriptionRefresh =
        SubscriptionRefresh.entries.firstOrNull { it.name.equals(result, ignoreCase = true) }
            ?: SubscriptionRefresh.Skipped
}

@Serializable
data class KsuUpdateYamlRequest(
    val yamlContent: String,
    val expectedYaml: String,
    val expectedUrl: String,
    val expectedLastUpdated: Long,
)

@Serializable
data class KsuRevertYamlRequest(
    val expectedYaml: String,
    val expectedUrl: String,
    val expectedLastUpdated: Long,
)

@Serializable
data class KsuSelectedProxyRequest(val proxyName: String)

@Serializable
data class KsuValidateConfigRequest(
    val yaml: String,
    val dnsSettingsJson: String,
    val dnsWireOverrideJson: String,
)

@Serializable
data class KsuYamlRequest(val yaml: String)

@Serializable
data class KsuValidationResponse(val error: String? = null)

@Serializable
data class KsuJsonPayloadResponse(val json: String? = null)

@Serializable
data class KsuOverrideSectionRequest(
    val section: String,
    val expectedJson: String,
    val candidateJson: String,
)

@Serializable
data class KsuDnsSavedResponse(
    val settingsJson: String = "",
    val invalid: Boolean = false,
)

@Serializable
data class KsuDnsApplyRequest(
    val settingsJson: String,
    val selectedProfileId: Long,
    val expectedRunId: String,
)

@Serializable
data class KsuDnsApplyResponse(val issue: String? = null, val outcome: String? = null)

@Serializable
data class KsuDnsStatusResponse(val statusJson: String? = null)

@Serializable
data class KsuFallbackGeoIpResponse(val available: Boolean = false)

@Serializable
data class KsuProbeRequest(
    val id: Long,
    val proxy: String,
    val kind: String,
    val arg: String,
)

@Serializable
data class KsuDailyTotalsDto(val tx: Long, val rx: Long) {
    init { require(tx >= 0 && rx >= 0) }
    fun toModel(): TrafficTotals = TrafficTotals(tx, rx)
}

@Serializable
data class KsuDailyTrafficResponse(
    val today: KsuDailyTotalsDto,
    val thisMonth: KsuDailyTotalsDto,
)

@Serializable
data class KsuFaultEventDto(
    val time: Long,
    val process: String,
    val kind: String,
    val code: Int = 0,
    val pid: Int = 0,
) {
    fun toModel(): FaultEvent? {
        val p = FaultProcess.entries.firstOrNull { it.name.equals(process, ignoreCase = true) } ?: return null
        val k = FaultKind.entries.firstOrNull { it.name.equals(kind, ignoreCase = true) } ?: return null
        return FaultEvent(time, p, k, code, pid)
    }
}

@Serializable
data class KsuDiagnosticsResponse(val events: List<KsuFaultEventDto> = emptyList())
