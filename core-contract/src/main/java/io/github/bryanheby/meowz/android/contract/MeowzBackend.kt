package io.github.bryanheby.meowz.android.contract

import android.app.Activity
import android.app.Application
import android.content.Context
import io.github.bryanheby.meowz.android.aidl.HostedVpnModeState
import io.github.bryanheby.meowz.android.aidl.SessionStats
import io.github.bryanheby.meowz.android.aidl.TrafficStats
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.RouteMode
import io.github.bryanheby.meowz.android.bg.HostedAppCaptureIssue
import io.github.bryanheby.meowz.android.diagnostics.FaultEvent
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.logbook.LogbookLevel
import io.github.bryanheby.meowz.android.logbook.LogbookPage
import io.github.bryanheby.meowz.android.net.IpGeo
import io.github.bryanheby.meowz.android.net.ProxyProbeTransport
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.DnsIssue
import io.github.bryanheby.meowz.android.preference.DnsPreference
import io.github.bryanheby.meowz.android.preference.DnsSettings
import io.github.bryanheby.meowz.android.preference.DnsWireOverride
import io.github.bryanheby.meowz.android.preference.ExitIpPreference
import io.github.bryanheby.meowz.android.preference.OverrideSection
import io.github.bryanheby.meowz.android.preference.ProfileOverrideValues
import io.github.bryanheby.meowz.android.preference.ThemeModePreference
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.SubscriptionRefresh
import io.github.bryanheby.meowz.android.repo.TrafficTotals
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

interface MeowzRuntimeController {
    val lifecycle: StateFlow<VpnLifecycle>
    val state: StateFlow<ServiceState>
    val traffic: StateFlow<TrafficStats>
    val profileName: StateFlow<String>
    val serviceIssue: StateFlow<String?>
    val messages: SharedFlow<String>
    val dnsIssues: SharedFlow<DnsIssue>
    val hostedMode: StateFlow<HostedVpnModeState?>
    val proxyForwarding: StateFlow<Boolean>
    val overlayForwarding: StateFlow<Boolean>
    val probeTransport: ProxyProbeTransport

    fun bind(context: Context)
    fun unbind(context: Context)
    fun refresh()

    /** Starts the proxy runtime. Returns a user-visible error message, or null on success. */
    suspend fun connect(context: Context): String?

    /** Stops the proxy runtime. Returns a user-visible error message, or null on success. */
    suspend fun disconnect(context: Context): String?

    suspend fun setProxyForwarding(enabled: Boolean): Int
    suspend fun sessionStats(): SessionStats?
    suspend fun applyDnsSettings(settings: String, selectedId: Long): String?
    suspend fun dnsStatus(): String?
}

interface MeowzProfileStore {
    fun observeAll(): Flow<List<ProfileRecord>>
    fun observeSelected(): Flow<ProfileRecord?>
    suspend fun getAll(): List<ProfileRecord>
    suspend fun getById(id: Long): ProfileRecord?
    suspend fun getSelected(): ProfileRecord?
    suspend fun select(id: Long)
    suspend fun add(name: String, url: String): ProfileRecord
    suspend fun addLocal(name: String, yamlContent: String): ProfileRecord
    suspend fun duplicate(id: Long, name: String): ProfileRecord?
    suspend fun update(id: Long, name: String, url: String)
    suspend fun setAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int)
    suspend fun delete(id: Long)
    suspend fun refresh(id: Long, onlyIfUnedited: Boolean = false): SubscriptionRefresh
    /** Return the committed record. A deleted or changed revision is an error on both paths. */
    suspend fun updateYaml(expected: ProfileRecord, yaml: String): ProfileRecord
    suspend fun revertYaml(expected: ProfileRecord): ProfileRecord
    suspend fun saveSelectedProxy(id: Long, proxyName: String, isCurrent: () -> Boolean)
}

interface MeowzConfigValidator {
    suspend fun validate(
        yaml: String,
        dns: DnsSettings = DnsSettings(),
        wireOverride: DnsWireOverride = DnsWireOverride(),
    ): String?

    suspend fun validateStructure(yaml: String): String?
    suspend fun previewProfileOverrides(yaml: String): ProfileOverrideValues?
    suspend fun checkFallbackGeoIp(): Boolean
}

interface MeowzPerAppStore {
    suspend fun load(): PerAppConfig
    suspend fun save(config: PerAppConfig)
    suspend fun inspectApplicationRules(mode: String, packages: Set<String>): Map<String, HostedAppCaptureIssue>
}

interface MeowzOverrideStore {
    suspend fun load(profileId: Long? = null): ConfigurationOverride
    suspend fun saveSection(
        profileId: Long?,
        section: OverrideSection,
        expected: ConfigurationOverride,
        candidate: ConfigurationOverride,
    ): ConfigurationOverride
}

interface MeowzRouteModeStore {
    suspend fun load(): RouteMode?
    suspend fun save(mode: RouteMode)
    suspend fun clear()
}

interface MeowzReloadEvents {
    val reloads: SharedFlow<Unit>
    val rejected: SharedFlow<String>
}

data class TrafficPeriods(val today: TrafficTotals, val thisMonth: TrafficTotals)

interface MeowzTrafficHistoryStore {
    suspend fun periods(): TrafficPeriods = TrafficPeriods(today(), thisMonth())
    suspend fun today(): TrafficTotals
    suspend fun thisMonth(): TrafficTotals
    suspend fun prune(keepDays: Long = 31)
}

interface MeowzLogbookStore {
    suspend fun read(
        before: Long = 0,
        since: Long = 0,
        limit: Int = 0,
        level: LogbookLevel? = null,
        kind: String? = null,
    ): LogbookPage
}

interface MeowzTrafficLedgerStore {
    suspend fun read(
        from: Long,
        to: Long,
        by: TrafficGroup,
        host: String? = null,
        app: String? = null,
        policy: String? = null,
        network: String? = null,
        order: TrafficOrder = TrafficOrder(),
        limit: Int? = null,
        offset: Int = 0,
    ): TrafficReport

    suspend fun clear(): Boolean
}

interface MeowzIpGeoStore {
    suspend fun lookup(ip: String): IpGeo
}

interface MeowzFaultDiagnosticsStore {
    fun recordUiFault(kind: FaultKind, code: Int = 0)
    suspend fun read(): List<FaultEvent>
    suspend fun clear()
}

interface MeowzTunAddressStore {
    suspend fun isSupported(): Boolean
    suspend fun load(): TunAddressPlan
    suspend fun save(plan: TunAddressPlan)
}

interface StartOnBootController {
    val enabled: StateFlow<Boolean>
    suspend fun set(enabled: Boolean)
}

enum class KsuProxyMode(val wire: String) {
    TPROXY("tproxy"),
    TUN("tun"),
    SYSTEM_PROXY("system_proxy"),
    ;

    companion object {
        fun fromWire(value: String?): KsuProxyMode =
            entries.firstOrNull { it.wire == value } ?: TPROXY
    }
}

sealed interface KsuConnectionStatus {
    data object Unknown : KsuConnectionStatus
    data object Connecting : KsuConnectionStatus
    data object Connected : KsuConnectionStatus
    data class CleartextBlocked(val message: String) : KsuConnectionStatus
    data class SocketMissing(val path: String) : KsuConnectionStatus
    data class PermissionDenied(val path: String) : KsuConnectionStatus
    data class PeerAuthFailed(val message: String) : KsuConnectionStatus
    data class DaemonError(val message: String) : KsuConnectionStatus
    data class Unavailable(val message: String) : KsuConnectionStatus
}

data class KsuCapabilitiesSnapshot(
    val tproxyV4: Boolean = false,
    val tproxyV6: Boolean = false,
    val firewallV4Backend: String? = null,
    val firewallV6Backend: String? = null,
    val tunSupported: Boolean = false,
    val diagnostics: List<String> = emptyList(),
)

/** Startup describes the proxy engine. The control socket can be healthy in every phase. */
enum class KsuStartupPhase {
    NONE, WAITING_NETWORK, RETRYING, FAILED, RECOVERY_BLOCKED;

    val waiting: Boolean get() = this == WAITING_NETWORK || this == RETRYING
}

data class KsuDaemonSnapshot(
    val connectionStatus: KsuConnectionStatus = KsuConnectionStatus.Unknown,
    val daemonVersion: String = "",
    val engineVersion: String = "",
    val pid: Int? = null,
    val socketPath: String = DEFAULT_KSU_SOCKET_PATH,
    val allowAppManage: Boolean = true,
    val revision: Long = 0,
    val desiredMode: KsuProxyMode = KsuProxyMode.TPROXY,
    val actualMode: KsuProxyMode? = null,
    val actualFirewallV4: String? = null,
    val actualFirewallV6: String? = null,
    val mixedPort: Int = 0,
    val tproxyPort: Int = 7893,
    val systemProxyAutoSet: Boolean = false,
    val systemProxyApplied: Boolean = false,
    val allowLan: Boolean = false,
    val capabilities: KsuCapabilitiesSnapshot = KsuCapabilitiesSnapshot(),
    val lastError: String? = null,
    val lastErrorCode: String? = null,
    val pendingCleanup: List<String> = emptyList(),
    val selectedProfileId: Long? = null,
    val startupPhase: KsuStartupPhase = KsuStartupPhase.NONE,
    val retryAttempt: Int = 0,
    val retryInSeconds: Int = 0,
    // Absent when disconnected or using an older daemon that only knows wildcard allowLan.
    val lan: KsuLanSnapshot? = null,
    // The daemon still honors a previously saved port beneath scoped user overrides.
    val legacyMixedPort: Int? = null,
) {
    companion object {
        const val DEFAULT_KSU_SOCKET_PATH = "/dev/meowz/meowz.sock"
    }
}

interface KsuDaemonControl {
    val pendingStart: StateFlow<Boolean?>
    val snapshot: StateFlow<KsuDaemonSnapshot>

    suspend fun testConnection(): Result<KsuDaemonSnapshot>
    suspend fun updateSocketPath(path: String)
    suspend fun resetSocketPath()
    suspend fun setProxyMode(mode: KsuProxyMode): Result<KsuDaemonSnapshot>
    suspend fun setSystemProxyAutoSet(enabled: Boolean): Result<KsuDaemonSnapshot>
    suspend fun setPorts(mixedPort: Int, tproxyPort: Int): Result<KsuDaemonSnapshot>
    suspend fun setAllowLan(enabled: Boolean): Result<KsuDaemonSnapshot>
    suspend fun refreshNetworkStatus(): Result<KsuDaemonSnapshot>
    suspend fun setLanPolicy(
        base: KsuDaemonSnapshot,
        mode: KsuLanMode,
        policy: KsuLanPolicy,
    ): Result<KsuDaemonSnapshot>
    suspend fun restartDaemonRuntime(): Result<KsuDaemonSnapshot>
}

interface MeowzBackend {
    val isKsu: Boolean
    val mixedListenerSettingsSupported: Boolean get() = runtime.lifecycle.value.mixedListener != null
    val supportsVpnNotifications: Boolean
    val runtime: MeowzRuntimeController
    val profiles: MeowzProfileStore
    val configValidator: MeowzConfigValidator
    val perApp: MeowzPerAppStore
    val overrides: MeowzOverrideStore
    val routeModes: MeowzRouteModeStore
    val reloadEvents: MeowzReloadEvents
    val trafficHistory: MeowzTrafficHistoryStore
    val logbook: MeowzLogbookStore
    val trafficLedger: MeowzTrafficLedgerStore
    val ipGeo: MeowzIpGeoStore
    val faultDiagnostics: MeowzFaultDiagnosticsStore
    val tunAddress: MeowzTunAddressStore
    val startOnBoot: StartOnBootController
    val dnsPreference: DnsPreference
    val themeMode: ThemeModePreference
    val showExitIp: ExitIpPreference
    val apiForSession: (ControllerSession) -> MeowzAndroidApi
    val ksuControl: KsuDaemonControl?

    suspend fun readEngineVersion(): String
    fun isRoutedViaTunnel(context: Context): Boolean
    fun onAppCreate(application: Application)
    fun onMainActivityCreate(activity: Activity)
}
