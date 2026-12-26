package io.github.bryanheby.meowz.android.bg

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.preference.MeowzRustTierPortSettings
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.rusttier.android.HostedAndroidInstallation
import org.rusttier.android.HostedOpen
import org.rusttier.android.HostedPhysicalLan
import org.rusttier.android.HostedPrefix
import org.rusttier.android.HostedRouteOffer
import org.rusttier.android.HostedPortActorLaneSlot
import org.rusttier.android.HostedPortActor
import org.rusttier.android.HostedPortForwardingControl
import org.rusttier.android.HostedServiceForwardingLane
import org.rusttier.android.HostedServiceForwardingWrite
import org.rusttier.android.ServicePortWrite
import org.rusttier.android.HostedPortReplyScope
import org.rusttier.android.HostedPortSettingsObserver
import org.rusttier.android.HostedRuntimeCallbacks
import org.rusttier.android.MeowzHostedPacketActor
import org.rusttier.android.MeowzHostedRouteReview
import org.rusttier.android.MeowzHostedTunRoutes
import org.rusttier.android.MeowzHostedUnderlay
import org.rusttier.android.RustTierHostedSession
import org.rusttier.android.hostedRoutePrefixes

/** One control-plane session for the existing VpnService. It cannot build or own another VPN. */
// Only constructed behind RustTierHostedSession.open's SDK_INT >= 33 gate.
@android.annotation.SuppressLint("NewApi")
internal class HostedVpnOwner(
    private val service: VpnService,
    private val connectivity: ConnectivityManager,
    physical: Network,
    physicalLinks: LinkProperties,
    val networkId: ULong,
    val generation: Long,
    private val portTransportReady: (HostedVpnOwner, HostedPortForwardingControl.Transport) -> Unit = { _, _ -> },
    private val routesChanged: (HostedVpnOwner) -> Unit,
    private val proxyRetired: (HostedVpnOwner, MeowzHostedPacketActor.ProxyQueue) -> Unit,
    private val invalidated: (HostedVpnOwner, Boolean) -> Unit,
) : HostedRuntimeCallbacks, HostedPortActor {
    private val live = AtomicBoolean(true)
    private val routeNoticePosted = AtomicBoolean()
    @Volatile private var physicalPath: Pair<Network, LinkProperties>? = physical to physicalLinks
    private val underlay = MeowzHostedUnderlay(service, connectivity, { physicalPath?.first }, live::get)
    @Volatile private var status: String? = null
    @Volatile private var installation: HostedAndroidInstallation? = null
    @Volatile private var packetActor: MeowzHostedPacketActor? = null
    @Volatile private var servicePortInstallation: HostedServicePortAttachment? = null
    @Volatile private var forwardingTransport: Pair<HostedServicePortAttachment, HostedPortForwardingControl.Transport>? = null
    private val forwardingControl = HostedPortForwardingControl(
        MeowzRustTierPortSettings.drafts, this, ::currentPortPreferenceTransport,
    )
    private val portWithdrawals = HostedPortWithdrawals()
    @Volatile private var parkingActor: MeowzHostedPacketActor? = null
    @Volatile private var offer: HostedRouteOffer? = null
    @Volatile private var installed = false
    @Volatile private var session: RustTierHostedSession? = null
    private val management = HostedPeerMoonManagement(
        session = { session },
        installed = { live.get() && installed && parkingActor == null },
        ownerGeneration = generation,
        currentMoonBinding = { offer?.key?.physicalNetwork?.takeIf(::currentMoonUnderlay) },
    )
    private val moonSocketObservations = AtomicInteger()
    private var controlThread: Thread? = null
    private var packetThread: Thread? = null
    private var observer: DefaultNetwork? = null

    fun currentPhysicalPath(): Pair<Network, LinkProperties>? {
        val (network, observed) = physicalPath ?: return null
        if (!underlay.isCurrent(network)) return null
        val links = connectivity.getLinkProperties(network) ?: return null
        return (network to links).takeIf {
            observed.underlayLinks().egress == links.underlayLinks().egress &&
                underlay.isCurrent(network)
        }
    }

    fun reviewUnderlayCurrent(): Boolean = currentPhysicalPath() != null

    fun currentPhysicalNetwork(): Network? = currentPhysicalPath()?.first

    private fun onUnderlayChanged(next: Pair<Network, LinkProperties>?) {
        if (!live.get()) return
        val previous = physicalPath
        physicalPath = next
        // A DNS metadata update does not change where RT's socket can send.
        if (previous?.first == next?.first &&
            previous?.second?.underlayLinks()?.egress == next?.second?.underlayLinks()?.egress
        ) return
        invalidateLocalPortBindings()
        // RT owns socket rebinding and retry. Only the packet lease changes
        // here. The Android interface stays installed until its plan changes.
        val refreshed = session?.refresh()
        android.util.Log.i("MeowzHostedUnderlay", "owner=$generation available=${next != null} refresh=$refreshed")
        if (refreshed == false) fence(underlayChanged = true)
        else if (next != null) notifyRouteOffer()
    }

    fun start() {
        check(reviewUnderlayCurrent())
        val directory = File(
            RustTierPrivateNamespace.authorityDirectory(Core.deviceStorage.createDeviceProtectedStorageContext().noBackupFilesDir),
            "rusttier-private-node",
        )
        try {
            Os.mkdir(directory.absolutePath, 0x1c0)
        } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.EEXIST) throw failure
        }
        val state = Os.lstat(directory.absolutePath)
        check(OsConstants.S_ISDIR(state.st_mode) && state.st_uid == Process.myUid() && state.st_mode and 0x1ff == 0x1c0)
        val runtime = (RustTierHostedSession.open(service, this, { installation }) as? HostedOpen.Ready)?.session
            ?: error("The approved hosted SDK is unavailable")
        session = runtime
        // Managed local routes only. Global, default route and DNS flags are all off.
        val profiles = JSONObject().put("generation", generation).put("profiles", JSONArray().put(
            JSONObject().put("id", networkId.toString(16).padStart(16, '0')).put("flags", 1),
        ))
        check(runtime.replaceProfiles(profiles.toString())?.isEmpty() == true)
        observer = DefaultNetwork(
            service,
            onLinks = { selected, links -> onUnderlayChanged(selected to links) },
            backgroundCallbacks = true,
        ) { selected, capabilities ->
            if (selected == null || capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true) {
                onUnderlayChanged(null)
            }
        }.also(DefaultNetwork::start)
        controlThread = Thread({
            try {
                if (runtime.run(directory.absolutePath) != null && live.get()) {
                    timber.log.Timber.w("The hosted RustTier SDK stopped before the owner retired")
                }
            } catch (_: Exception) {
                timber.log.Timber.w("The hosted RustTier control lane failed")
            } finally {
                fence()
            }
        }, "MeowZ hosted RustTier control").also(Thread::start)
    }

    fun invalidate() = fence()

    private fun currentServicePortInstallation(): HostedServicePortAttachment? =
        servicePortInstallation?.takeIf {
            live.get() && installed && parkingActor == null && packetActor != null && it.belongsTo(installation)
        }

    /** An in-memory reference only; the VPN lifecycle lock guards its installation identity. */
    fun currentPortPreferenceTransport(): HostedPortForwardingControl.Transport? =
        forwardingTransport?.takeIf { it.first === currentServicePortInstallation() }?.second

    fun startLocalPortForwarding(sequence: Long, selection: HostedPortForwardingControl.Selection): String? =
        forwardingControl.start(sequence, selection)

    fun stopLocalPortForwarding() = forwardingControl.stop()

    suspend fun enableLocalPortPreference(
        sequence: Long,
        selection: HostedPortForwardingControl.Selection,
        expectedRevision: Long,
        confirmedTransport: HostedPortForwardingControl.Transport,
    ): String? = forwardingControl.enablePersistent(
        sequence, selection, MeowzRustTierPortSettings.preferences, expectedRevision,
        confirmedTransport = confirmedTransport,
    )

    suspend fun disableLocalPortPreference(expectedRevision: Long): String? =
        HostedPortForwardingControl.disablePersistent(
            MeowzRustTierPortSettings.preferences, expectedRevision, forwardingControl,
        )

    fun resumeLocalPortPreference(sequence: Long, ready: HostedPortForwardingControl.Transport) {
        // An old actor notification must never start a later TUN on the same owner.
        if (currentPortPreferenceTransport() !== ready) return
        forwardingControl.resumePersistent(sequence, ready, MeowzRustTierPortSettings.preferences)
    }

    override fun currentThread(): Thread? =
        packetThread?.takeIf { it.isAlive && currentServicePortInstallation() != null }

    override fun reserve(
        open: () -> HostedServiceForwardingLane?,
        skip: () -> Boolean,
        fence: () -> Unit,
        replyScope: HostedPortReplyScope,
    ): HostedPortActor.Reservation? {
        val reader = packetActor ?: return null
        val installedPort = currentServicePortInstallation() ?: return null
        val plan = HostedPortActorLaneSlot.Plan<MeowzHostedPacketActor.ServiceLane>(
            current = { packetActor === reader && currentServicePortInstallation() === installedPort },
            open = { open()?.let(::PortLane) },
            skip = skip,
            fence = fence,
            replyScope = replyScope,
        )
        if (!reader.stageServiceLane(plan)) return null
        return object : HostedPortActor.Reservation {
            override fun arm() = packetActor === reader && reader.armServiceLane(plan)
            override fun wake() {
                if (packetActor === reader) reader.wake()
            }
            override fun retire() { reader.retireServiceLane(plan) }
            override fun settle() = reader.settleServiceLane(plan)
        }
    }

    private class PortLane(private val sdk: HostedServiceForwardingLane) : MeowzHostedPacketActor.ServiceLane {
        override fun dispatch(): ServicePortWrite = when (sdk.dispatch()) {
            HostedServiceForwardingWrite.Wrote -> ServicePortWrite.Wrote
            HostedServiceForwardingWrite.Empty -> ServicePortWrite.Empty
            HostedServiceForwardingWrite.WaitWritable -> ServicePortWrite.WaitWritable
            HostedServiceForwardingWrite.Denied -> ServicePortWrite.Denied
        }

        override fun reply(packet: ByteArray) {
            // The actor has already claimed the reply and will not fall back
            // to ordinary egress on any SDK result.
            sdk.reply(packet)
        }

        override fun close() = sdk.close()
    }

    private fun invalidateLocalPortBindings() {
        forwardingTransport = null
        forwardingControl.stop()
        servicePortInstallation = null
    }

    private fun fence(underlayChanged: Boolean = false) {
        if (live.compareAndSet(true, false)) {
            invalidateLocalPortBindings()
            management.retire()
            packetActor?.retire()
            offer?.let { session?.revoke(it) }
            invalidated(this, underlayChanged)
        }
    }

    private fun proposal(): HostedRouteOffer? = session?.routeProposal()?.takeIf {
        live.get() && it.key.selection == generation && MeowzHostedRouteReview.read(networkId, it) != null
    }

    fun review(): MeowzHostedRouteReview? = if (installed) null else proposal()?.let { MeowzHostedRouteReview.read(networkId, it) }

    fun approvedOffer(token: Long): HostedRouteOffer? = proposal()?.takeIf { !installed && it.key.token == token }

    fun reconnectionOffer(): HostedRouteOffer? =
        if (installed) null else currentRouteOffer()

    fun currentRouteOffer(): HostedRouteOffer? = if (reviewUnderlayCurrent()) proposal() else null

    fun isCurrentOffer(expected: HostedRouteOffer): Boolean = proposal()?.key == expected.key

    fun awaitingFreshOffer(expected: HostedRouteOffer): Boolean =
        live.get() && session != null && (!reviewUnderlayCurrent() || !isCurrentOffer(expected))

    fun installedInterfaceName(): String? = installation?.interfaceName

    fun replaceProxyQueue(queue: MeowzHostedPacketActor.ProxyQueue): Boolean =
        live.get() && parkingActor == null && packetActor?.replaceProxy(queue) == true

    fun cancelProxyReplacement(queue: MeowzHostedPacketActor.ProxyQueue) {
        packetActor?.cancelProxyReplacement(queue)
    }

    fun ownsProxyQueue(queue: MeowzHostedPacketActor.ProxyQueue): Boolean =
        live.get() && parkingActor == null && packetActor?.ownsProxyQueue(queue) == true

    fun wakeProxyQueue() { packetActor?.wake() }

    fun ownsInstalledReader(expected: HostedRouteOffer): Boolean =
        installed && packetActor != null && packetThread?.isAlive == true &&
            installation?.key == expected.key && isCurrentOffer(expected)

    /**
     * Preserve the same authenticated RT route lease while replacing the
     * Android reader. The native active acknowledgement still enforces the
     * original local transport. No worker may write the retiring descriptor.
     */
    suspend fun parkReader(): Boolean = withContext(Dispatchers.IO) {
        val actor = packetActor ?: return@withContext true
        parkingActor = actor
        invalidateLocalPortBindings()
        management.invalidateMoonDiagnostics()
        actor.retire()
        packetThread?.join(3_000)
        if (packetThread?.isAlive == true) return@withContext false
        actor.close()
        packetActor = null
        packetThread = null
        installation = null
        installed = false
        parkingActor = null
        true
    }

    suspend fun runManagementCommand(op: String, args: Any?, sequence: Long): String =
        management.command(op, args, sequence, networkId.toString(16).padStart(16, '0'))

    fun snapshot(confirmedInstallation: Long?, observePeers: Boolean): String? {
        val body = status ?: return null
        val native = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!live.get() || native.optLong("selectionGeneration") != generation) return null
        val confirmedRoute = offer?.takeIf {
            confirmedInstallation != null && installed && isCurrentOffer(it)
        }
        val ready = confirmedRoute != null && native.optBoolean("hasInterface")
        native.put("hasInterface", ready)
        management.observe(ready, observePeers, confirmedInstallation)
        management.decorate(native, ready)
        native.optJSONArray("profiles")?.let { profiles ->
            for (i in 0 until profiles.length()) {
                profiles.optJSONObject(i)?.let { profile ->
                    val profileReady = ready && profile.optBoolean("hasInterface")
                    profile.put("hasInterface", profileReady)
                    val managed = confirmedRoute?.signedNetworks?.singleOrNull()?.takeIf {
                        profileReady && profile.optString("id") == networkId.toString(16).padStart(16, '0')
                    }?.managed.orEmpty()
                    profile.put("hostedManagedRoutes", JSONArray(managed.map {
                        JSONObject().put("destination", it.destination).put("via", it.via ?: JSONObject.NULL)
                    }))
                }
            }
        }
        val review = review()
        val reader = packetActor
        val localInstallation = installation
        fun isCurrentReader() = reader != null && packetActor === reader && localInstallation != null &&
            installation === localInstallation && live.get() && installed && parkingActor == null &&
            servicePortInstallation?.belongsTo(localInstallation) == true
        val portSettings = currentHostedPortSettings(
            generation, confirmedInstallation?.takeIf { ready }, ::isCurrentReader,
            load = { MeowzRustTierPortSettings.drafts.load() },
            read = forwardingControl::readback,
            interfaceName = localInstallation?.interfaceName,
            withdrawals = portWithdrawals,
        )
        return JSONObject().put("reviewNetwork", networkId.toString(16).padStart(16, '0'))
            .put("reviewRevision", review?.revision?.toString()).put("backend", "rusttier-one")
            .put("sdkVersion", "0.1.0").put("sdkSource", PRODUCT_TREE).put("sdkSourceArchiveSha256", RUSTTIER_ARCHIVE)
            .put("verifiedCurrentPrivateScope", true).put("fullNativeDiagnosticsEnabled", false)
            .put("controllerScopeReady", ready)
            .put("hostedServicePort", portSettings)
            .put("ownerAttachment", generation).put("ownerSelectionGeneration", generation).put("ownerPhysicalEpoch", generation)
            .put("ownerInstallationSequence", confirmedInstallation)
            .put("hostedMoonProbe", confirmedInstallation?.takeIf { ready && management.supportsMoonDiagnostics(it) }?.let {
                JSONObject().put("version", 1).put("ownerInstallationSequence", it)
                    .put("ownerAttachment", generation).put("ownerSelectionGeneration", generation)
                    .put("ownerPhysicalEpoch", generation).put("network", networkId.toString(16).padStart(16, '0'))
            })
            .put("supportedOperations", if (ready && management.ready) JSONArray(HostedPeerMoonManagement.operations) else JSONArray())
            .put("events", if (ready && management.ready) management.events(generation) else JSONArray())
            .put("connection", native)
            .put("routeReview", review?.let {
                JSONObject().put("token", it.key.token).put("assigned", JSONArray(it.assigned))
                    .put("managed", JSONArray(it.managed.map { route ->
                        JSONObject().put("destination", route.destination).put("via", route.via ?: JSONObject.NULL)
                    }))
            } ?: JSONObject.NULL).toString()
    }

    suspend fun attach(
        next: HostedRouteOffer,
        fd: ParcelFileDescriptor,
        local: Inet4Address,
        width: Int,
        proxy: MeowzHostedPacketActor.ProxyQueue?,
        apps: HostedAppPolicy,
        capture: HostedInventoryCapture,
        replacedInterface: String?,
        physicalLan: HostedPhysicalLan,
        stillCurrent: () -> Boolean,
    ): String? {
        val runtime = session ?: return "review_expired"
        if (!reviewUnderlayCurrent()) return "physical_changed"
        // The previous reader has already been retired by the host. The current
        // SDK offer may be a new revision of the same selected network.
        if (proposal()?.key != next.key || packetActor != null) {
            return "review_expired"
        }
        val localPrefix = HostedPrefix.fromAddress(local.address, width)
            ?: return "android_installation_missing"
        val effective = next.plan.forPhysicalLan(physicalLan) ?: return "rusttier_address_lan_conflict"
        offer = next
        // Read the actual Android network and LinkProperties after Builder.establish().
        val expected = HostedTunInstallationExpectation(
            effective, localPrefix, proxy != null, replacedInterface, physicalLan.routes,
        )
        installation = withTimeoutOrNull(4_000) {
            var evidence = findInstallation(next, expected, physicalLan)
            while (evidence == null && live.get() && stillCurrent() && isCurrentOffer(next)) {
                delay(50)
                evidence = findInstallation(next, expected, physicalLan)
            }
            evidence
        }
        if (!stillCurrent()) return "superseded"
        val (physical, physicalLinks) = currentPhysicalPath() ?: return "physical_changed"
        if (MeowzHostedTunRoutes.physicalLan(physicalLinks) != physicalLan) return "physical_changed"
        if (!isCurrentOffer(next)) return "review_expired"
        val acknowledgedInstallation = installation ?: return "android_installation_missing"
        val nativePortOwnerBeforeAck = runCatching(runtime::privateSdkOwnerId).getOrDefault(0L)
        if (!runtime.acknowledgeTransport(next, local, width)) {
            return if (!isCurrentOffer(next)) "review_expired" else "native_installation_rejected"
        }
        val nativePortOwnerAfterAck = runCatching(runtime::privateSdkOwnerId).getOrDefault(0L)
        // Optional read-only proof must not reject an otherwise accepted normal VPN installation.
        val portAttachment = HostedServicePortAttachment.afterTransportAck(
            true, acknowledgedInstallation, next.key, nativePortOwnerBeforeAck, nativePortOwnerAfterAck,
        )
        if (!stillCurrent()) return "superseded"
        val inventory = hostedAppInventory(service)
        fun vote(configured: VpnAppCapture?, effective: VpnAppCapture?, owner: HostedUidGroup?): HostedAppVote {
            val configuredVote = configured.vote(owner)
            val effectiveVote = effective.vote(owner)
            return if (configuredVote == effectiveVote) configuredVote else HostedAppVote.Undecidable
        }
        fun permits(packet: ByteArray, configured: VpnAppCapture?, effective: VpnAppCapture?): Boolean {
            if (configured == null || effective == null || effective.capturesNone) return false
            if (configured.mode == "all" && effective.mode == "all") return true
            val tuple = TunFlowTuple.read(packet) ?: return false
            return vote(configured, effective, ownerGroup(tuple, inventory)) == HostedAppVote.Allow
        }
        val actor = try {
            MeowzHostedPacketActor(
                fd, runtime, next, live::get, physicalLan.routes, effective.routes, proxy,
                proxyRetired = { proxyRetired(this, it) },
                permitRustTier = { packet -> permits(packet, apps.rustTier, capture.rustTier) },
                permitProxy = { packet -> permits(packet, apps.proxy, capture.proxy) },
                ordinaryFactory = if (capture.needsOrdinaryDirect) ({ wake ->
                    val logged = AtomicBoolean()
                    checkNotNull(HostedOrdinaryLane.open(local, { tuple ->
                        val owner = ownerGroup(tuple, inventory)
                        owner?.takeIf {
                            vote(apps.rustTier, capture.rustTier, it) == HostedAppVote.Allow &&
                                vote(apps.proxy, capture.proxy, it) == HostedAppVote.Deny
                        }?.let { HostedOrdinaryLane.AppIdentity(it.uid, it.representative) }
                    }, { socket ->
                        val bound = !service.isLockdownEnabled && reviewUnderlayCurrent() &&
                            underlay.bind(socket, next.key.token) != null && reviewUnderlayCurrent()
                        if (bound && logged.compareAndSet(false, true)) {
                            android.util.Log.i("MeowzOrdinaryEgress", "protected_ordinary_socket_bound")
                        }
                        bound
                    }, wake))
                }) else null,
                // A read-only observer. A staged SDK adapter enters through this actor's control lane.
                portSettings = HostedPortSettingsObserver<ParcelFileDescriptor>(owner = this),
                confirmServiceInstallation = {
                    // This callback already runs on the sole packet actor, with its original descriptor.
                    servicePortInstallation = portAttachment?.takeIf {
                        runCatching {
                            it.confirm(
                                installationIsCurrent = {
                                    live.get() && installed && parkingActor == null && session === runtime &&
                                        offer?.key == next.key && it.belongsTo(installation)
                                },
                                descriptorIsValid = { fd.fileDescriptor.valid() },
                                observeInstalledRoute = { runtime.routeProposal()?.key },
                                nativeOwnerId = runtime::privateSdkOwnerId,
                            )
                        }.getOrDefault(false)
                    }
                    forwardingTransport = servicePortInstallation?.let { confirmed ->
                        HostedPortForwardingControl.Transport.fromInstalledVpn(
                            hostedSession = runtime, routeToken = next.key.token, descriptor = fd,
                            local = local, prefix = width, signedNetwork = networkId.toLong(),
                            tunNetwork = acknowledgedInstallation.network,
                            interfaceName = acknowledgedInstallation.interfaceName,
                            underlay = physical, underlayAddresses = physicalLinks.linkAddresses.map { it.address },
                            service = service, underlayCurrent = ::reviewUnderlayCurrent,
                        )?.let { confirmed to it }
                    }
                    // This callback runs on the packet reader. Only enqueue a
                    // notification here; the service supplies the published sequence.
                    forwardingTransport?.second?.let { portTransportReady(this, it) }
                },
            )
        } catch (_: IllegalStateException) {
            return "rusttier_app_rules_need_direct"
        }
        var published = false
        try {
            if (!withContext(Dispatchers.IO) { actor.prepareOrdinary() }) return "rusttier_app_rules_need_direct"
            val stale = when {
                !live.get() || !stillCurrent() -> "superseded"
                currentPhysicalPath()?.let { MeowzHostedTunRoutes.physicalLan(it.second) } != physicalLan -> "physical_changed"
                !isCurrentOffer(next) -> "review_expired"
                else -> null
            }
            if (stale != null) return stale
            packetActor = actor
            installed = true
            packetThread = Thread({
                try {
                    actor.run()
                } catch (_: Exception) {
                    timber.log.Timber.w("The hosted TUN packet actor stopped after an I/O failure")
                } finally {
                    if (parkingActor !== actor) fence()
                }
            }, "MeowZ sole hosted TUN actor")
            packetThread?.start()
            published = true
            return null
        } finally {
            // Once launched, parkReader/stop owns retirement. A cancelled
            // preparation must close the unpublished actor and its wake FD.
            if (!published) {
                if (packetActor === actor) {
                    packetActor = null
                    packetThread = null
                    installed = false
                }
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { actor.close() }
            }
        }
    }

    private fun ownerGroup(tuple: TunFlowTuple, inventory: HostedAppInventory): HostedUidGroup? =
        inventory.group(service.connectionOwnerUid(
            tuple.protocol, tuple.source, tuple.sourcePort, tuple.destination, tuple.destinationPort,
        ))

    @Suppress("DEPRECATION")
    private fun findInstallation(
        offer: HostedRouteOffer,
        expected: HostedTunInstallationExpectation,
        physicalLan: HostedPhysicalLan,
    ): HostedAndroidInstallation? =
        connectivity.allNetworks.mapNotNull { candidate ->
            val caps = connectivity.getNetworkCapabilities(candidate) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || caps.ownerUid != Process.myUid()) return@mapNotNull null
            val link = connectivity.getLinkProperties(candidate) ?: return@mapNotNull null
            val name = link.interfaceName ?: return@mapNotNull null
            val addresses = link.linkAddresses.mapNotNull {
                HostedPrefix.fromAddress(it.address.address, it.prefixLength)
            }.toSet()
            val routes = link.hostedRoutePrefixes(RouteInfo.RTN_UNICAST)
            val excluded = link.hostedRoutePrefixes(RouteInfo.RTN_THROW)
            // The retiring link can advertise the same transport and signed RT
            // plan. Wait for the replacement link with the intended proxy role.
            if (!expected.matches(name, link.mtu, addresses, routes, excluded)) return@mapNotNull null
            HostedAndroidInstallation(offer.key, candidate, name, physicalLan)
        }.singleOrNull()

    fun isStopped(): Boolean = !live.get() && session == null && controlThread == null &&
        packetThread == null && packetActor == null

    suspend fun stop(): Boolean = withContext(Dispatchers.IO) {
        live.set(false)
        invalidateLocalPortBindings()
        management.retire()
        observer?.stop()
        observer = null
        packetActor?.retire()
        packetThread?.join(3_000)
        if (packetThread?.isAlive == true) return@withContext false
        packetActor?.close()
        packetActor = null
        packetThread = null
        offer?.let { session?.revoke(it) }
        installation = null
        installed = false
        session?.close()
        controlThread?.join(3_000)
        if (controlThread?.isAlive == true) return@withContext false
        session = null
        controlThread = null
        true
    }

    override fun protectSocket(fd: Int, binding: Long): String? = underlay.bind(fd, binding)
    private fun currentMoonUnderlay(binding: Long): Boolean =
        installed && parkingActor == null && offer?.key?.physicalNetwork == binding &&
            offer?.key == installation?.key && reviewUnderlayCurrent()

    override fun protectMoonSocket(fd: Int, binding: Long): Boolean {
        // The callback also serves background Moon paths and carries no request ticket.
        var protected = "not-run"
        var bound = "not-run"
        var terminal = MeowzHostedUnderlay.Stage.OwnerChanged
        val usable = currentMoonUnderlay(binding) && underlay.bind(fd, binding) { stage ->
            terminal = stage
            when (stage) {
                MeowzHostedUnderlay.Stage.Protected -> protected = "ok"
                MeowzHostedUnderlay.Stage.ProtectRejected -> protected = "failed"
                MeowzHostedUnderlay.Stage.Bound -> bound = "ok"
                MeowzHostedUnderlay.Stage.BindFailed -> bound = "failed"
                else -> Unit
            }
        } != null
        val current = usable && currentMoonUnderlay(binding)
        if (usable) terminal = if (current) MeowzHostedUnderlay.Stage.Ready else MeowzHostedUnderlay.Stage.OwnerChanged
        if (moonSocketObservations.getAndUpdate { minOf(it + 1, 32) } < 32) {
            android.util.Log.i("MeowzHostedMoon", "moon-socket-callback owner=$generation" +
                " protect=$protected bind=$bound outcome=${terminal.wire}")
        }
        return current
    }

    override fun resolveMoonHost(name: String, binding: Long): String? {
        val candidate = name.removeSuffix(".")
        if (!currentMoonUnderlay(binding) || candidate.length !in 1..253 || candidate.split('.').any {
                it.length !in 1..63 || it.first() == '-' || it.last() == '-' ||
                    it.any { char -> char !in 'a'..'z' && char !in 'A'..'Z' && char !in '0'..'9' && char != '-' }
            }
        ) return null
        val physical = currentPhysicalNetwork() ?: return null
        val addresses = runCatching {
            physical.getAllByName(candidate).asSequence()
                .filterNot { it.isAnyLocalAddress || it.isLinkLocalAddress || it.isLoopbackAddress || it.isMulticastAddress }
                .mapNotNull { it.hostAddress?.substringBefore('%') }.distinct().take(8).toList()
        }.getOrNull() ?: return null
        return addresses.takeIf { it.isNotEmpty() && currentMoonUnderlay(binding) }?.let { JSONArray(it).toString() }
    }
    override fun publishStatus(encoded: String) {
        if (!live.get() || encoded.length > 262_144) return
        status = encoded
        notifyRouteOffer()
    }
    override fun publishMoons(encoded: String) = Unit
    override fun publishManagement(encoded: String) = management.publish(encoded)
    override fun publishMoonProbe(encoded: String) = Unit
    override fun publishPeerSpeed(encoded: String) = Unit
    private fun notifyRouteOffer() {
        if (live.get() && routeNoticePosted.compareAndSet(false, true)) routesChanged(this)
    }

    fun consumeRouteNotice() {
        routeNoticePosted.set(false)
    }

    override fun hostedChanged() {
        if (!live.get()) return
        packetActor?.wake()
        // The admitted SDK uses this callback for both packets and signed
        // route changes. The service combines notices and reads the latest offer.
        notifyRouteOffer()
    }
    override fun writeHostedPacket(packet: ByteArray): Int = if (live.get()) packetActor?.writeHosted(packet) ?: -1 else -1

    companion object {
        const val PRODUCT_TREE = "f2dde6f67b01aca791e158cc4c812e25ad500904"
        const val RUSTTIER_ARCHIVE = "82a6308c586395e4934478e82222b57091f8d7e73bdcdb3646143497addc1fad"
    }
}
