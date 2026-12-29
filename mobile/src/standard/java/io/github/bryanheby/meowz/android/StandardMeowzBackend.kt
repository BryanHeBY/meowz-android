package io.github.bryanheby.meowz.android

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.getSystemService
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.RouteMode
import io.github.bryanheby.meowz.android.bg.HostedAppCaptureIssue
import io.github.bryanheby.meowz.android.bg.MeowzAndroidInstance
import io.github.bryanheby.meowz.android.bg.VpnService
import io.github.bryanheby.meowz.android.bg.hostedAppCaptureIssues
import io.github.bryanheby.meowz.android.boot.StartOnBoot
import io.github.bryanheby.meowz.android.contract.KsuDaemonControl
import io.github.bryanheby.meowz.android.contract.MeowzBackend
import io.github.bryanheby.meowz.android.contract.MeowzConfigValidator
import io.github.bryanheby.meowz.android.contract.MeowzFaultDiagnosticsStore
import io.github.bryanheby.meowz.android.contract.MeowzIpGeoStore
import io.github.bryanheby.meowz.android.contract.MeowzLogbookStore
import io.github.bryanheby.meowz.android.contract.MeowzOverrideStore
import io.github.bryanheby.meowz.android.contract.MeowzPerAppStore
import io.github.bryanheby.meowz.android.contract.MeowzProfileStore
import io.github.bryanheby.meowz.android.contract.MeowzReloadEvents
import io.github.bryanheby.meowz.android.contract.MeowzRouteModeStore
import io.github.bryanheby.meowz.android.contract.MeowzRuntimeController
import io.github.bryanheby.meowz.android.contract.MeowzTrafficHistoryStore
import io.github.bryanheby.meowz.android.contract.MeowzTrafficLedgerStore
import io.github.bryanheby.meowz.android.contract.MeowzTunAddressStore
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.contract.StartOnBootController
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.database.PrivateDatabase
import io.github.bryanheby.meowz.android.database.toRecord
import io.github.bryanheby.meowz.android.diagnostics.FaultDiagnostics
import io.github.bryanheby.meowz.android.diagnostics.FaultEvent
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.diagnostics.FaultProcess
import io.github.bryanheby.meowz.android.logbook.LogbookLevel
import io.github.bryanheby.meowz.android.logbook.LogbookPage
import io.github.bryanheby.meowz.android.logbook.LogbookReader
import io.github.bryanheby.meowz.android.net.IpGeo
import io.github.bryanheby.meowz.android.net.IpGeoLookup
import io.github.bryanheby.meowz.android.net.ProxyProbeTransport
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.ConfigurationOverrideStore
import io.github.bryanheby.meowz.android.preference.CoreBehaviorRuntime
import io.github.bryanheby.meowz.android.preference.DataStore
import io.github.bryanheby.meowz.android.preference.DnsIssue
import io.github.bryanheby.meowz.android.preference.DnsPreference
import io.github.bryanheby.meowz.android.preference.DnsSettings
import io.github.bryanheby.meowz.android.preference.DnsSettingsStore
import io.github.bryanheby.meowz.android.preference.DnsWireOverride
import io.github.bryanheby.meowz.android.preference.ExitIpPreference
import io.github.bryanheby.meowz.android.preference.OverrideSection
import io.github.bryanheby.meowz.android.preference.ProfileOverrideValues
import io.github.bryanheby.meowz.android.preference.RouteModeStore
import io.github.bryanheby.meowz.android.preference.ThemeMode
import io.github.bryanheby.meowz.android.preference.ThemeModePreference
import io.github.bryanheby.meowz.android.preference.TunAddressPlan
import io.github.bryanheby.meowz.android.preference.TunAddressStore
import io.github.bryanheby.meowz.android.repo.ConfigValidator
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppRepository
import io.github.bryanheby.meowz.android.repo.ProfileRepository
import io.github.bryanheby.meowz.android.repo.SubscriptionRefresh
import io.github.bryanheby.meowz.android.repo.TrafficHistoryRepository
import io.github.bryanheby.meowz.android.repo.TrafficTotals
import io.github.bryanheby.meowz.android.subscription.SubscriptionUpdateWorker
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficLedgerReader
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficReport
import io.github.bryanheby.meowz.android.ui.screens.home.defaultNetworkIsVpn
import io.github.bryanheby.meowz.android.vpn.ConfigReloader
import io.github.bryanheby.meowz.android.vpn.ControllerSession
import io.github.bryanheby.meowz.android.vpn.ServiceState
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import io.github.bryanheby.meowz.android.vpn.VpnStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class StandardMeowzBackend(
    private val appContext: Context,
    private val scope: CoroutineScope,
) : MeowzBackend {

    override val isKsu: Boolean = false
    override val mixedListenerSettingsSupported: Boolean
        get() = io.github.bryanheby.meowz.android.core.MeowzAndroidCore.nativeProfileMixedCapability() >= 2
    override val supportsVpnNotifications: Boolean = true
    override val ksuControl: KsuDaemonControl? = null

    private val apiFactory = MeowzAndroidApi.SessionFactory()
    val vpn: VpnStateRepository = VpnStateRepository()
    private val profileRepo = ProfileRepository()
    private val validator = ConfigValidator()
    private val perAppRepo = PerAppRepository()
    private val historyRepo = TrafficHistoryRepository()
    private val ipGeoLookup = IpGeoLookup { MeowzAndroidInstance.homeDir(appContext) }
    private val logbookReader = LogbookReader(::activeController) { MeowzAndroidInstance.homeDir(appContext) }
    private val ledgerReader = TrafficLedgerReader(::activeController) { MeowzAndroidInstance.homeDir(appContext) }

    private fun activeController(): MeowzAndroidApi? =
        vpn.lifecycle.value.session?.let(apiFactory::forSession)

    override val apiForSession: (ControllerSession) -> MeowzAndroidApi = apiFactory::forSession

    override val runtime: MeowzRuntimeController = object : MeowzRuntimeController {
        override val lifecycle: StateFlow<VpnLifecycle> = vpn.lifecycle
        override val state: StateFlow<ServiceState> = vpn.state
        override val traffic = vpn.traffic
        override val profileName: StateFlow<String> = vpn.profileName
        override val serviceIssue: StateFlow<String?> = vpn.serviceIssue
        override val messages: SharedFlow<String> = vpn.messages
        override val dnsIssues: SharedFlow<DnsIssue> = vpn.dnsIssues
        override val hostedMode = vpn.hostedMode
        override val proxyForwarding: StateFlow<Boolean> = vpn.proxyForwarding
        override val overlayForwarding: StateFlow<Boolean> = vpn.overlayForwarding
        override val probeTransport: ProxyProbeTransport = vpn

        override fun bind(context: Context) = vpn.bind(context)
        override fun unbind(context: Context) = vpn.unbind(context)
        override fun refresh() = vpn.refresh()

        override suspend fun connect(context: Context): String? =
            try {
                if (VpnService.start(context)) null
                else context.getString(R.string.home_start_refused)
            } catch (e: IllegalStateException) {
                Timber.w(e, "startVpnService refused")
                context.getString(R.string.home_start_refused)
            }

        override suspend fun disconnect(context: Context): String? =
            if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) {
                if (VpnService.stopProxy(context)) null
                else context.getString(R.string.home_vpn_stop_refused)
            } else {
                try {
                    vpn.requestStop(context)
                    null
                } catch (_: SecurityException) {
                    context.getString(R.string.home_vpn_stop_refused)
                }
            }

        override suspend fun setProxyForwarding(enabled: Boolean): Int = vpn.setProxyForwarding(enabled)

        override suspend fun sessionStats() = withContext(Dispatchers.IO) { vpn.sessionStats() }

        override suspend fun applyDnsSettings(settings: String, selectedId: Long): String? =
            withContext(Dispatchers.IO) { vpn.applyDnsSettings(settings, selectedId) }

        override suspend fun dnsStatus(): String? = withContext(Dispatchers.IO) { vpn.dnsStatus() }
    }

    override val profiles: MeowzProfileStore = object : MeowzProfileStore {
        override fun observeAll(): Flow<List<ProfileRecord>> =
            profileRepo.observeAll().map { rows -> rows.map { it.toRecord() } }

        override fun observeSelected(): Flow<ProfileRecord?> =
            profileRepo.observeSelected().map { it?.toRecord() }

        override suspend fun getAll(): List<ProfileRecord> =
            profileRepo.getAll().map { it.toRecord() }

        override suspend fun getById(id: Long): ProfileRecord? =
            profileRepo.getById(id)?.toRecord()

        override suspend fun getSelected(): ProfileRecord? =
            profileRepo.getSelected()?.toRecord()

        override suspend fun select(id: Long) = profileRepo.select(id)

        override suspend fun add(name: String, url: String): ProfileRecord =
            profileRepo.add(name, url).toRecord()

        override suspend fun addLocal(name: String, yamlContent: String): ProfileRecord =
            profileRepo.addLocal(name, yamlContent).toRecord()

        override suspend fun duplicate(id: Long, name: String): ProfileRecord? =
            profileRepo.duplicate(id, name)?.toRecord()

        override suspend fun update(id: Long, name: String, url: String) =
            profileRepo.update(id, name, url)

        override suspend fun setAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int) =
            profileRepo.setAutoUpdate(id, enabled, intervalHours)

        override suspend fun delete(id: Long) {
            profileRepo.delete(id)
        }

        override suspend fun refresh(id: Long, onlyIfUnedited: Boolean): SubscriptionRefresh =
            profileRepo.refresh(id, onlyIfUnedited)

        override suspend fun updateYaml(expected: ProfileRecord, yaml: String) = profileRepo.updateYaml(expected, yaml)

        override suspend fun revertYaml(expected: ProfileRecord) = profileRepo.revertYaml(expected)

        override suspend fun saveSelectedProxy(id: Long, proxyName: String, isCurrent: () -> Boolean) =
            profileRepo.saveSelectedProxy(id, proxyName, isCurrent)
    }

    override val configValidator: MeowzConfigValidator = object : MeowzConfigValidator {
        override suspend fun validate(
            yaml: String,
            dns: DnsSettings,
            wireOverride: DnsWireOverride,
        ): String? = validator.validate(yaml, dns, wireOverride)

        override suspend fun validateStructure(yaml: String): String? = validator.validateStructure(yaml)

        override suspend fun previewProfileOverrides(yaml: String): ProfileOverrideValues? =
            withContext(Dispatchers.IO) { CoreBehaviorRuntime.preview(yaml) }

        override suspend fun checkFallbackGeoIp(): Boolean =
            withContext(Dispatchers.IO) { MeowzAndroidInstance.checkFallbackCountryData(appContext) }
    }

    override val perApp: MeowzPerAppStore = object : MeowzPerAppStore {
        override suspend fun load(): PerAppConfig = perAppRepo.load()
        override suspend fun save(config: PerAppConfig) = perAppRepo.save(config)
        override suspend fun inspectApplicationRules(
            mode: String,
            packages: Set<String>,
        ): Map<String, HostedAppCaptureIssue> = hostedAppCaptureIssues(appContext, mode, packages)
    }

    override val overrides: MeowzOverrideStore = object : MeowzOverrideStore {
        override suspend fun load(profileId: Long?): ConfigurationOverride =
            withContext(Dispatchers.IO) { ConfigurationOverrideStore.default.load(profileId) }

        override suspend fun saveSection(
            profileId: Long?,
            section: OverrideSection,
            expected: ConfigurationOverride,
            candidate: ConfigurationOverride,
        ): ConfigurationOverride = withContext(Dispatchers.IO) {
            ConfigurationOverrideStore.default.saveSection(profileId, section, expected, candidate)
        }
    }

    override val routeModes: MeowzRouteModeStore = object : MeowzRouteModeStore {
        override suspend fun load(): RouteMode? = withContext(Dispatchers.IO) { RouteModeStore.default.load() }
        override suspend fun save(mode: RouteMode) = withContext(Dispatchers.IO) { RouteModeStore.default.save(mode) }
        override suspend fun clear() = withContext(Dispatchers.IO) { RouteModeStore.default.clear() }
    }

    override val reloadEvents: MeowzReloadEvents = object : MeowzReloadEvents {
        override val reloads: SharedFlow<Unit> get() = ConfigReloader.default.reloads
        override val rejected: SharedFlow<String> get() = ConfigReloader.default.rejected
    }

    override val trafficHistory: MeowzTrafficHistoryStore = object : MeowzTrafficHistoryStore {
        override suspend fun today(): TrafficTotals = historyRepo.today()
        override suspend fun thisMonth(): TrafficTotals = historyRepo.thisMonth()
        override suspend fun prune(keepDays: Long) = historyRepo.prune(keepDays)
    }

    override val logbook: MeowzLogbookStore = object : MeowzLogbookStore {
        override suspend fun read(
            before: Long,
            since: Long,
            limit: Int,
            level: LogbookLevel?,
            kind: String?,
        ): LogbookPage = logbookReader.read(before, since, limit, level, kind)
    }

    override val trafficLedger: MeowzTrafficLedgerStore = object : MeowzTrafficLedgerStore {
        override suspend fun read(
            from: Long,
            to: Long,
            by: TrafficGroup,
            host: String?,
            app: String?,
            policy: String?,
            network: String?,
            order: TrafficOrder,
            limit: Int?,
            offset: Int,
        ): TrafficReport = ledgerReader.read(from, to, by, host, app, policy, network, order, limit, offset)

        override suspend fun clear(): Boolean = ledgerReader.clear()
    }

    override val ipGeo: MeowzIpGeoStore = object : MeowzIpGeoStore {
        override suspend fun lookup(ip: String): IpGeo = ipGeoLookup.lookup(ip)
    }

    override val faultDiagnostics: MeowzFaultDiagnosticsStore = object : MeowzFaultDiagnosticsStore {
        override fun recordUiFault(kind: FaultKind, code: Int) {
            runCatching { FaultDiagnostics.record(FaultProcess.UI, kind, code) }
                .onFailure { Timber.w(it, "recording fault failed") }
        }

        override suspend fun read(): List<FaultEvent> = FaultDiagnostics.read()

        override suspend fun clear() = FaultDiagnostics.clear()
    }

    override val tunAddress: MeowzTunAddressStore = object : MeowzTunAddressStore {
        override suspend fun isSupported(): Boolean =
            withContext(Dispatchers.IO) { MeowzAndroidCore.tunAddressPlanSupported }

        override suspend fun load(): TunAddressPlan =
            withContext(Dispatchers.IO) { TunAddressStore.default.load() }

        override suspend fun save(plan: TunAddressPlan) =
            withContext(Dispatchers.IO) { TunAddressStore.default.save(plan) }
    }

    override val startOnBoot: StartOnBootController by lazy {
        val state = MutableStateFlow(StartOnBoot.isEnabled(appContext))
        object : StartOnBootController {
            override val enabled: StateFlow<Boolean> = state.asStateFlow()
            override suspend fun set(enabled: Boolean) {
                StartOnBoot.setEnabled(appContext, enabled)
                state.value = enabled
            }
        }
    }

    override val dnsPreference: DnsPreference by lazy {
        DnsPreference(
            loadSaved = { DnsSettingsStore.default.load() },
            commit = runtime::applyDnsSettings,
            readStatus = runtime::dnsStatus,
        )
    }

    override val themeMode: ThemeModePreference by lazy {
        ThemeModePreference(
            read = { ThemeMode.fromWire(DataStore.themeMode) },
            write = { DataStore.themeMode = it.toWire() },
        )
    }

    override val showExitIp: ExitIpPreference by lazy {
        ExitIpPreference(
            scope = scope,
            read = { DataStore.showExitIp },
            write = { DataStore.showExitIp = it },
        )
    }

    override suspend fun readEngineVersion(): String =
        runCatching { MeowzAndroidCore.nativeVersion() }.getOrDefault("")

    override fun isRoutedViaTunnel(context: Context): Boolean = context.defaultNetworkIsVpn()

    override fun onAppCreate(application: Application) {
        Core.init(application)
        if (isMainProcess(application)) {
            onMainProcessCreate(application)
        }
    }

    private fun isMainProcess(application: Application): Boolean {
        val name = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val pid = android.os.Process.myPid()
            application.getSystemService<ActivityManager>()
                ?.runningAppProcesses
                ?.firstOrNull { it.pid == pid }
                ?.processName
        } ?: return true
        return name == application.packageName
    }

    override fun onMainActivityCreate(activity: Activity) {
        scope.launch(Dispatchers.IO) {
            try {
                MeowzAndroidInstance.prepareEngineHome(activity.applicationContext)
            } catch (e: Exception) {
                Timber.w(e, "prepareEngineHome failed")
            }
        }
    }

    fun onMainProcessCreate(application: Application) {
        scope.launch(Dispatchers.IO) {
            try {
                PrivateDatabase.profileDao.getAll()
            } catch (e: Exception) {
                Timber.w(e, "database warm-up failed")
            }
        }
        SubscriptionUpdateWorker.schedule(application)
    }
}
