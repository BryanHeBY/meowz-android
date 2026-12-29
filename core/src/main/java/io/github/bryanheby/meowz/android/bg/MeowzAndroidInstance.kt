package io.github.bryanheby.meowz.android.bg

import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.aidl.ControllerEndpoint
import io.github.bryanheby.meowz.android.aidl.SessionStats
import io.github.bryanheby.meowz.android.aidl.TrafficStats
import io.github.bryanheby.meowz.android.contract.MixedListenerStatus
import io.github.bryanheby.meowz.android.core.BuildConfig
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.preference.CaptivePortalConfig
import io.github.bryanheby.meowz.android.preference.CaptivePortalStore
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.ConfigurationOverrideStore
import io.github.bryanheby.meowz.android.preference.CoreBehaviorRuntime
import io.github.bryanheby.meowz.android.preference.DnsHostsRuntime
import io.github.bryanheby.meowz.android.preference.DnsMode
import io.github.bryanheby.meowz.android.preference.FakeIpFilterRuntime
import io.github.bryanheby.meowz.android.preference.DnsIssue
import io.github.bryanheby.meowz.android.preference.DnsSettings
import io.github.bryanheby.meowz.android.preference.DnsSettingsStore
import io.github.bryanheby.meowz.android.preference.Ipv6Override
import io.github.bryanheby.meowz.android.preference.RouteModeStore
import io.github.bryanheby.meowz.android.traffic.TrafficNetwork
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber

internal class DnsActivationException(val issue: DnsIssue) : RuntimeException(issue.message)

class MeowzAndroidInstance(profile: ClashProfile) {
    val profile = profile.copy()
    val activeConfig = requireNotNull(ActiveConfig.of(this.profile))
    val profileName: String get() = profile.name
    @Volatile internal var appliedDns: DnsSettings? = null
    @Volatile internal var appliedOverride: ConfigurationOverride? = null
    internal var appliedCaptivePortal: CaptivePortalConfig? = null
        private set
    internal var fallbackTransition = 0L
    internal var fallbackRecovery = false

    companion object {
        private val random by lazy { SecureRandom() }

        private fun mintCredential(): String =
            ByteArray(32).also(random::nextBytes).joinToString("") { String.format(Locale.US, "%02x", it) }

        /// The engine home dir (`.../no_backup/meow`). meow-rs resolves
        /// geodata at `$XDG_CONFIG_HOME/meow/Country.mmdb`, i.e. relative to
        /// this dir's parent.
        fun homeDir(context: Context): File =
            File(Core.deviceStorage.noBackupFilesDir, "meow").apply { mkdirs() }

        /// Seed bundled GeoX databases and register the home dir with meow-rs
        /// (which also sets `XDG_CONFIG_HOME`). Idempotent and cheap on repeat
        /// calls. Needed before [MeowzAndroidCore.nativeValidateConfig] so config
        /// validation (YAML editor, config import) can load the GeoIP DB even
        /// when the VPN has never been started this process.
        fun prepareEngineHome(context: Context): File {
            val dir = homeDir(context)
            copyGeoxAssets(context, dir)
            MeowzAndroidCore.nativeSetHomeDir(dir.absolutePath)
            return dir
        }

        /** Must be awaited on the I/O path; native state is process-local. */
        fun checkFallbackCountryData(context: Context): Boolean {
            prepareEngineHome(context)
            return MeowzAndroidCore.nativeCheckFallbackGeoIp()
        }

        // Copy bundled GeoX databases from APK assets into the engine home
        // dir. Only an exact copy of the current asset counts as installed.
        // Asset names follow the upstream release naming; targets follow
        // meow-rs's discovery names (`Country.mmdb` with capital C, see
        // meow_config::default_geoip_path).
        private fun copyGeoxAssets(context: Context, configDir: File) {
            val files = listOf(
                "country.mmdb" to "Country.mmdb",
                "GeoLite2-ASN.mmdb" to "GeoLite2-ASN.mmdb",
            )
            for ((assetName, targetName) in files) {
                val target = File(configDir, targetName)
                try {
                    val expected = context.assets.open("geox/$assetName").use(::assetDigest)
                    if (target.isFile && target.inputStream().use(::assetDigest).contentEquals(expected)) continue
                    // Independent processes can stage the same bytes without competing
                    // for a temporary name or exposing a partially written database.
                    val staged = File.createTempFile("geox-", ".asset", configDir)
                    try {
                        context.assets.open("geox/$assetName").use { input ->
                            staged.outputStream().use { output ->
                                check(input.copyTo(output) > 0)
                                output.fd.sync()
                            }
                        }
                        android.system.Os.rename(staged.path, target.path)
                    } finally {
                        staged.delete()
                    }
                    Timber.d("MeowzAndroidInstance: seeded $targetName from APK assets")
                } catch (e: Exception) {
                    Timber.w(e, "MeowzAndroidInstance: failed to seed $targetName from assets")
                }
            }
        }

        private fun assetDigest(input: java.io.InputStream): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return digest.digest()
                digest.update(buffer, 0, count)
            }
        }
    }

    private var blockAppUdp443 = false
    internal var dnsHijacking = true
        private set

    private var prevTx: Long = 0
    private var prevRx: Long = 0
    private var lastUpdate: Long = 0

    // Set once the engine is up, for the Statistics screen; see sessionStats.
    @Volatile private var meter: NetworkTrafficMeter? = null
    private var networks: DefaultNetwork? = null
    @Volatile private var physicalPaths: PhysicalNetworkEpochs<Network>? = null
    internal val physicalNetwork: Network? get() = physicalPaths?.observedNetwork
    internal fun directDnsPath(): PhysicalNetworkEpochs.Path<Network>? = physicalPaths?.current
    internal suspend fun awaitRustTierPhysicalPath(timeoutMillis: Long): PhysicalNetworkEpochs.Path<Network>? {
        val paths = physicalPaths ?: return null
        // Retry a refused registration only when the existing recovery is
        // waiting for a path. A successfully registered observer is reused.
        if (paths.current == null && physicalPaths === paths) networks?.start()
        withContext(Dispatchers.IO) { paths.retryPending() }
        return paths.awaitCurrent(timeoutMillis)?.takeIf { physicalPaths === paths && paths.isCurrent(it) }
    }
    internal fun rustTierRunTicket(): String? = controllerEndpoint?.authorizationHeader()
    internal fun rustTierProfileDigest(): String =
        io.github.bryanheby.meowz.android.preference.RustTierPrivateConsentStore.selectionDigest(activeConfig.yaml)

    internal fun rustTierTrialSnapshot(id: Long, observePeers: Boolean): String? {
        val ticket = rustTierRunTicket() ?: return null
        return MeowzAndroidCore.nativeRustTierPrivateSnapshot(ticket, id, observePeers)
    }
    internal fun rustTierTrialCommand(
        id: Long, selectionGeneration: Long, physicalEpoch: Long, commandJson: String,
    ): String? {
        val ticket = rustTierRunTicket() ?: return null
        return MeowzAndroidCore.nativeRustTierPrivateCommand(ticket, id, selectionGeneration, physicalEpoch, commandJson)
    }
    internal fun isCurrentDirectDnsPath(path: PhysicalNetworkEpochs.Path<Network>): Boolean =
        physicalPaths?.isCurrent(path) == true
    internal fun proxyEgressPath(): PhysicalNetworkEpochs.EgressPath<Network>? =
        physicalPaths?.currentEgressPath()
    internal fun isCurrentProxyEgressPath(path: PhysicalNetworkEpochs.EgressPath<Network>): Boolean =
        physicalPaths?.isCurrentEgressPath(path) == true
    internal var controllerEndpoint: ControllerEndpoint? = null
        private set

    // JNI startup blocks while loading remote proxy/rule providers. Keep it
    // off the service's main thread so lifecycle callbacks remain responsive.
    // Await completion before establishing the TUN; cancellation still waits
    // for native startup to unwind before BaseService tears the engine down.
    suspend fun start(configDir: File, context: Context) = withContext(Dispatchers.IO) {
        // Seed the engine home dir with bundled GeoX databases so meow-rs
        // never has to reach the network on first start — the upstream
        // pre-VPN fetch in meow-config goes via raw github.com which is
        // unreliable on censored / metered links. APK assets are populated
        // at build time by the `:core:downloadGeoxAssets` Gradle task.
        copyGeoxAssets(context, configDir)
        // Register the native home before the cold DNS preflight below.

        val configFile = File(configDir, "config.yaml")
        // Runtime-only stripping and DNS injection run in the core for both
        // the cached candidate check and the engine load.
        val yaml = activeConfig.yaml
        // A DNS rollback restores the previous engine snapshot. A normal start
        // reads the next-start overrides once, before applying any of them.
        val override = appliedOverride ?: ConfigurationOverrideStore.default.effective(profile.id.takeIf { it > 0 })
        blockAppUdp443 = override.blocksAppUdp443
        dnsHijacking = override.interceptsPlainDns
        val runtimeYaml = when (override.ipv6) {
            Ipv6Override.INHERIT -> yaml
            Ipv6Override.FORCE_ON -> MeowzAndroidCore.nativeOverrideIpv6(yaml, true)
            Ipv6Override.FORCE_OFF -> MeowzAndroidCore.nativeOverrideIpv6(yaml, false)
        }
        // The shared user route-mode pick overrides the profile's `mode:`; empty
        // follows the profile.
        val routeMode = RouteModeStore.default.load()?.wire.orEmpty()
        // Read the global switch even when recovering a profile. A rollback
        // must not restore an old enabled preference after the user turned it off.
        val captivePortal = if (BuildConfig.RUSTTIER_PRIVATE_TRIAL) CaptivePortalConfig()
            else CaptivePortalStore.forContext(context).load()
        val capability = mintCredential()
        // Before the start, so the traffic ledger counts days in the
        // device's zone from its first flush.
        pushTimeZone()
        DnsSettingsStore.default.withSavedValue { saved ->
            val dns = appliedDns ?: saved
            val selected = activeConfig.takeIf { it.profileId > 0 }
            val issue = DnsSettingsStore.default.startupActivationIssue(
                dns, selected, registerHome = { MeowzAndroidCore.nativeSetHomeDir(configDir.absolutePath) },
                policyFor = { override.dnsWireOverride }, validate = { source, wire, policy ->
                    MeowzAndroidCore.nativeCheckCachedDnsForProfile(
                        source, wire, policy, activeConfig.profileId.takeIf { fallbackTransition > 0 } ?: 0L,
                        fallbackTransition, fallbackRecovery,
                    )
                },
            )
            if (issue != null) throw DnsActivationException(issue)
            val withCore = CoreBehaviorRuntime.apply(runtimeYaml, override.coreBehavior)
            val builtinDns = dns.mode == DnsMode.LEGACY_BUILTIN
            val sourceDnsRequiresBuiltin = builtinDns && MeowzAndroidCore.nativeSourceDnsRequiresBuiltin(yaml)
            val withHosts = DnsHostsRuntime.apply(withCore, override.dnsHosts, builtinDns)
            val withFilter = FakeIpFilterRuntime.apply(withHosts, override.fakeIpFilter, builtinDns)
            val withMixed = override.mixedPort?.let { port ->
                requireNotNull(MeowzAndroidCore.nativeOverrideMixedPort(withFilter, port)) {
                    "Invalid Mixed listener configuration"
                }
            } ?: withFilter
            configFile.writeText(withMixed)
            val dashboardSecret = mintCredential()
            val settings = dns.encode()
            val nameserverPolicy = override.dnsWireOverride.wire()
            val portalRules = captivePortal.runtimeRules()
            val port = if (portalRules.isEmpty()) {
                MeowzAndroidCore.nativeStartEngine(
                    context as? VpnService, "127.0.0.1:9090", dashboardSecret, routeMode, settings,
                    activeConfig.profileId, capability, sourceDnsRequiresBuiltin, nameserverPolicy,
                    fallbackTransition, fallbackRecovery,
                )
            } else {
                MeowzAndroidCore.nativeStartEngineWithPortal(
                    context as? VpnService, "127.0.0.1:9090", dashboardSecret, routeMode, settings,
                    activeConfig.profileId, capability, sourceDnsRequiresBuiltin, nameserverPolicy,
                    fallbackTransition, fallbackRecovery, portalRules,
                )
            }
            if (port <= 0) {
                val error = MeowzAndroidCore.nativeGetLastError()
                DnsIssue.entries.firstOrNull { it.name == error }?.let { throw DnsActivationException(it) }
                val message = context.getString(io.github.bryanheby.meowz.android.core.R.string.vpn_start_core_failed)
                throw object : IllegalStateException(message), BaseService.UserVisibleVpnFailure {}
            }
            appliedDns = dns
            appliedOverride = override
            appliedCaptivePortal = captivePortal
            controllerEndpoint = ControllerEndpoint(port, capability)
        }
        val meter = NetworkTrafficMeter(startedAt = System.currentTimeMillis())
        var selectedCapabilities: NetworkCapabilities? = null
        val paths = PhysicalNetworkEpochs<Network>(
            onEgressChanged = { network, revision ->
                val links = context.getSystemService(android.net.ConnectivityManager::class.java)
                    .getLinkProperties(network)
                val local = org.json.JSONArray(links?.localIpv4Cidrs().orEmpty()).toString()
                MeowzAndroidCore.nativeResetOutboundForRunChecked(
                    capability, revision, network.describe(selectedCapabilities), local,
                )
            },
            onPathPublished = { (context as? VpnService)?.hostedProxyPathChanged(this@MeowzAndroidInstance) },
            publishRevision = { revision, available ->
                MeowzAndroidCore.nativeAdvanceDirectDnsForRun(capability, revision, available)
            },
        )
        physicalPaths = paths
        networks = DefaultNetwork(
            context,
            onSelected = paths::selecting,
            backgroundCallbacks = true,
            onLinks = { network, links -> paths.update(network, links.underlayLinks()) },
        ) { network, capabilities ->
            selectedCapabilities = capabilities
            paths.select(network.takeIf {
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            })
            // Every network change also re-reads the zone: one that moves
            // the device to another is, more often than not, a trip.
            pushTimeZone()
            if (network != null) {
                MeowzAndroidCore.nativeSetTrafficInterface(capabilities?.ledgerLabel() ?: TrafficNetwork.OTHER)
            }
            meter.onNetwork(
                capabilities?.trafficKind(),
                MeowzAndroidCore.nativeGetUploadTraffic(),
                MeowzAndroidCore.nativeGetDownloadTraffic(),
            )
        }.also { it.start() }
        this@MeowzAndroidInstance.meter = meter
        Timber.d("MeowzAndroidInstance: engine started")
    }

    /** Tells the engine's traffic ledger which day it is where the device is. */
    private fun pushTimeZone() {
        val now = Instant.now()
        val rules = ZoneId.systemDefault().rules
        val next = rules.nextTransition(now)
        MeowzAndroidCore.nativeSetTimeZone(
            rules.getOffset(now).totalSeconds,
            next?.toEpochSecond() ?: 0L,
            next?.offsetAfter?.totalSeconds ?: 0,
        )
    }

    /** Whether the started engine's profile lets the VPN carry IPv6. */
    fun tunIpv6(): Boolean = MeowzAndroidCore.nativeTunIpv6()

    fun mixedListenerStatus(): MixedListenerStatus? =
        controllerEndpoint?.authorizationHeader()?.let(MeowzAndroidCore::nativeMixedListenerStatus)?.let { json ->
            runCatching {
                Json.decodeFromString<MixedListenerStatus>(json)
            }.getOrNull()
        }

    class TunRetirementPending(message: String) : RuntimeException(message)

    fun startTun2Socks(vpnService: android.net.VpnService, fd: Int, overlayConfig: String, attachment: Long) {
        val capability = checkNotNull(controllerEndpoint).authorizationHeader()
        val result = MeowzAndroidCore.nativeStartTun2Socks(
            vpnService, fd, 1053, OverlayPlatform.rootPath(), overlayConfig, blockAppUdp443, capability, attachment,
        )
        if (result == MeowzAndroidCore.TUN_RETIREMENT_PENDING) {
            throw TunRetirementPending(MeowzAndroidCore.nativeGetLastError())
        }
        if (result != 0) {
            throw RuntimeException("Failed to start tun2socks: ${MeowzAndroidCore.nativeGetLastError()}")
        }
        Timber.d("MeowzAndroidInstance: tun2socks started")
    }

    // A real egress transition or loss fences the proxy queue immediately,
    // while DNS-only metadata refreshes preserve the live egress epoch.
    internal fun hostedProxyRevision(): Long = physicalPaths?.proxyEgressEpoch ?: 0L

    internal fun hostedProxyQueue(config: String, attachment: Long): MeowzHostedPacketActor.ProxyQueue {
        val revision = hostedProxyRevision()
        val ticket = checkNotNull(controllerEndpoint).authorizationHeader()
        val result = MeowzAndroidCore.nativeOpenHostedProxyPackets(config, ticket, attachment, blockAppUdp443)
        if (result == MeowzAndroidCore.TUN_RETIREMENT_PENDING) throw TunRetirementPending("Hosted packet queue is retiring")
        check(result == 0) { "The MeowZ packet queue failed to start" }
        val wake = MeowzAndroidCore.nativeDupHostedProxyWakeFd(ticket, attachment)
        check(wake >= 0) { "The hosted packet queue did not issue a wake descriptor" }
        return MeowzHostedPacketActor.ProxyQueue(
            ticket, attachment, revision, android.os.ParcelFileDescriptor.adoptFd(wake), ::hostedProxyRevision,
        )
    }

    fun ownsTunAttachment(attachment: Long): Boolean {
        val endpoint = controllerEndpoint ?: return false
        return MeowzAndroidCore.nativeOwnsTunAttachment(endpoint.authorizationHeader(), attachment)
    }

    fun stopTun2Socks(attachment: Long): Boolean {
        val endpoint = controllerEndpoint ?: return false
        return MeowzAndroidCore.nativeStopTun2Socks(endpoint.authorizationHeader(), attachment)
    }

    suspend fun stop(): Boolean {
        physicalPaths?.retire()
        physicalPaths = null
        networks?.stop()
        networks = null
        meter = null
        val runTicket = controllerEndpoint?.authorizationHeader().orEmpty()
        val stopped = withContext(Dispatchers.IO) { MeowzAndroidCore.nativeStopEngine(runTicket) }
        if (stopped) {
            controllerEndpoint = null
            Timber.d("MeowzAndroidInstance: engine stopped")
        }
        return stopped
    }

    /** The session so far, or null until the engine is up. Any thread. */
    fun sessionStats(): SessionStats? =
        meter?.read(MeowzAndroidCore.nativeGetUploadTraffic(), MeowzAndroidCore.nativeGetDownloadTraffic())

    fun requestTrafficUpdate(): TrafficStats {
        val tx = MeowzAndroidCore.nativeGetUploadTraffic()
        val rx = MeowzAndroidCore.nativeGetDownloadTraffic()
        val now = System.currentTimeMillis()
        val elapsed = if (lastUpdate > 0) now - lastUpdate else 1000L
        val stats = TrafficStats(
            txRate = if (elapsed > 0) (tx - prevTx) * 1000 / elapsed else 0,
            rxRate = if (elapsed > 0) (rx - prevRx) * 1000 / elapsed else 0,
            txTotal = tx,
            rxTotal = rx,
        )
        prevTx = tx
        prevRx = rx
        lastUpdate = now
        return stats
    }
}
