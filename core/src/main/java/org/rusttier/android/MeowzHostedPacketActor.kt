package org.rusttier.android

import android.net.InetAddresses
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.bryanheby.meowz.android.bg.HostedOrdinaryLane
import io.github.bryanheby.meowz.android.bg.HostedPacketEgress
import io.github.bryanheby.meowz.android.bg.HostedPacketRoute
import io.github.bryanheby.meowz.android.bg.hostedPacketEgress
import io.github.bryanheby.meowz.android.bg.hostedPacketRoute
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.diagnostics.FaultDiagnostics
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.diagnostics.FaultProcess
import io.github.bryanheby.meowz.android.diagnostics.ProxyQueueRetirement
import java.io.Closeable
import java.io.FileDescriptor
import java.net.Inet4Address

/** The VpnService lends its only nonblocking TUN to this actor until [run] returns. */
// Only constructed behind RustTierHostedSession.open's SDK_INT >= 33 gate.
@android.annotation.SuppressLint("NewApi")
internal class MeowzHostedPacketActor(
    private val tun: ParcelFileDescriptor,
    private val session: RustTierHostedSession,
    private val offer: HostedRouteOffer,
    // A local, nonblocking epoch check. It must never reenter the SDK.
    private val currentOwner: () -> Boolean,
    private val physicalDirect: Set<HostedPrefix>,
    private val claimed: Set<HostedPrefix>,
    proxy: ProxyQueue?,
    private val proxyRetired: (ProxyQueue) -> Unit,
    private val permitRustTier: ((ByteArray) -> Boolean)? = null,
    private val permitProxy: ((ByteArray) -> Boolean)? = null,
    ordinaryFactory: ((() -> Unit) -> HostedOrdinaryLane)? = null,
    private val confirmServiceInstallation: () -> Unit,
    private val portSettings: HostedPortSettingsObserver<ParcelFileDescriptor>? = null,
) : Closeable {
    internal class ProxyQueue(
        val runTicket: String,
        val attachment: Long,
        val underlayRevision: Long,
        val wake: ParcelFileDescriptor,
        val currentUnderlayRevision: () -> Long,
    ) {
        internal val adoption = HostedProxyQueueAdoption()
        @Volatile var wakeOwnedByActor = false
            internal set
        fun isCurrent() = underlayRevision > 0L && currentUnderlayRevision() == underlayRevision
        suspend fun awaitAdoption(timeoutMs: Long): Boolean? = adoption.await(timeoutMs)
        fun adoptionResult(): Boolean? = adoption.result
    }

    internal interface ServiceLane : Closeable {
        fun reply(packet: ByteArray)
        fun dispatch(): ServicePortWrite
    }

    private val state = Any()
    private val proxyConfigured = proxy != null
    private var proxyQueue = proxy
    private val stagedProxy = HostedProxyQueueStaging(
        ProxyQueue::adoption, { queue -> runCatching(queue.wake::close) },
    )
    private val serviceSlots = HostedPortActorLaneSlot<ServiceLane>()
    private val changed = ParcelFileDescriptor.createPipe().also { pipe ->
        try {
            pipe.forEach {
                val fd = it.fileDescriptor
                Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
            }
        } catch (failure: Throwable) {
            pipe.forEach { runCatching(it::close) }
            throw failure
        }
    }
    private val echoReplies = HostedIcmpEchoReplies(
        offer.advertisedAddresses.mapNotNullTo(HashSet()) { cidr ->
            InetAddresses.parseNumericAddress(cidr.substringBefore('/')) as? Inet4Address
        },
        SystemClock::elapsedRealtime,
    )
    @Volatile private var retired = false
    private var actor: Thread? = null
    private var started = false
    private var closed = false
    private val changedByte = byteArrayOf(1)
    private val ordinary = try {
        ordinaryFactory?.invoke(::wake)
    } catch (error: Throwable) {
        changed.forEach { runCatching(it::close) }
        throw error
    }

    init {
        // Constructor failure leaves the initial descriptor with the caller.
        proxy?.wakeOwnedByActor = true
    }

    /** SDK callbacks schedule work and never touch the TUN. */
    fun wake() = synchronized(state) {
        if (!closed) signal()
    }

    fun replaceProxy(queue: ProxyQueue): Boolean = synchronized(state) {
        if (!proxyConfigured || closed || retired || actor == null || !currentOwner() || !queue.isCurrent())
            return@synchronized false
        stagedProxy.stage(queue, ::signal).also { if (it) queue.wakeOwnedByActor = true }
    }

    /** Withdraw only an unadopted replacement; the caller never closes an accepted wake FD. */
    fun cancelProxyReplacement(queue: ProxyQueue): Boolean = synchronized(state) { stagedProxy.cancel(queue) }

    fun ownsProxyQueue(queue: ProxyQueue): Boolean = synchronized(state) {
        actor != null && !closed && !retired && currentOwner() && proxyQueue === queue &&
            queue.adoptionResult() == true && queue.isCurrent()
    }

    fun stageServiceLane(plan: HostedPortActorLaneSlot.Plan<ServiceLane>): Boolean =
        serviceSlots.stage(plan)

    fun armServiceLane(plan: HostedPortActorLaneSlot.Plan<ServiceLane>): Boolean =
        serviceSlots.arm(plan).also { if (it) wake() }

    fun retireServiceLane(plan: HostedPortActorLaneSlot.Plan<ServiceLane>): Boolean =
        serviceSlots.retire(plan).also { if (it) wake() }

    fun settleServiceLane(plan: HostedPortActorLaneSlot.Plan<ServiceLane>): Boolean = serviceSlots.settled(plan)

    /** Linearizes against the final TUN write. Join the actor before releasing the descriptor. */
    fun retire() {
        portSettings?.retiring(this)
        synchronized(state) {
            retired = true
            stagedProxy.rejectPending()
            proxyQueue?.takeIf { it.adoptionResult() == null }?.adoption?.finish(false)
            ordinary?.retire()
            if (!closed) signal()
        }
    }

    fun portSettingsState(installation: Long, configuration: Long): HostedPortControlReadback =
        portSettings?.read(this, installation, configuration) ?: HostedPortControlReadback()

    /** Invoke synchronously from this session's native write lease on the actor. */
    fun writeHosted(packet: ByteArray): Int = synchronized(state) {
        val written = write(packet, packet.size)
        if (written == packet.size) echoReplies.requestDelivered(packet)
        written
    }

    fun prepareOrdinary(): Boolean = ordinary?.start() ?: true

    fun run() {
        synchronized(state) {
            check(!started && !closed)
            started = true
            actor = Thread.currentThread()
        }
        try {
            ordinary.use {
                confirmServiceInstallation()
                portSettings?.entered(this, null)
                pump()
            }
        } finally {
            synchronized(state) {
                // The pump has stopped, even if its SDK lanes need time to finish closing.
                // A new Core wake descriptor must never be staged onto this reader now.
                retired = true
                stagedProxy.rejectPending()
                proxyQueue?.takeIf { it.adoptionResult() == null }?.adoption?.finish(false)
            }
            try {
                serviceSlots.stop()
            } finally {
                try {
                    portSettings?.exited(this)
                } finally {
                    synchronized(state) {
                        actor = null
                    }
                }
            }
        }
    }

    override fun close() {
        synchronized(state) {
            check(actor == null) { "Wait for the packet actor before closing descriptors" }
            if (!closed) {
                closed = true
                retired = true
                changed.forEach { runCatching(it::close) }
                proxyQueue?.wake?.let { runCatching(it::close) }
                proxyQueue?.takeIf { it.adoptionResult() == null }?.adoption?.finish(false)
                stagedProxy.rejectPending()
            }
        }
        ordinary?.close()
    }

    private fun signal() {
        nonblocking { Os.write(changed[1].fileDescriptor, changedByte, 0, 1) }
    }

    private fun write(packet: ByteArray, length: Int): Int {
        if (actor !== Thread.currentThread() || retired || !currentOwner()) return -1
        return nonblocking { Os.write(tun.fileDescriptor, packet, 0, length) }
    }

    private fun pump() {
        // The installed TUN is acknowledged against this exact route offer.
        // A fixed 1500-byte read can truncate a larger IP packet irreversibly.
        val frame = ByteArray(offer.plan.mtu)
        val proxyOutput = ByteArray(frame.size)
        val wakeBytes = ByteArray(64)
        var pendingProxyOutput = 0
        val proxyIngress = HostedProxyIngress()
        var pendingOrdinaryFrame: ByteArray? = null
        var ordinaryReady = ordinary != null
        var hostedReady = true
        var service: ServiceLane? = null
        var serviceReady = false
        val tunEvent = pollFd(tun.fileDescriptor)
        val hostEvent = pollFd(changed[0].fileDescriptor).apply { events = OsConstants.POLLIN.toShort() }
        val tunEvents = arrayOf(tunEvent, hostEvent)
        fun proxyPoll() = proxyQueue?.let {
            pollFd(it.wake.fileDescriptor).apply { events = OsConstants.POLLIN.toShort() }
        }
        var proxyEvent = proxyPoll()
        var pollEvents = proxyEvent?.let { tunEvents + it } ?: tunEvents
        fun discardProxy(reason: ProxyQueueRetirement) {
            // A lost or changed egress invalidates the Core queue.
            // Drop queued proxy frames while the shared TUN keeps draining RT.
            val old = synchronized(state) {
                val queue = proxyQueue ?: return
                proxyQueue = null
                if (queue.adoptionResult() == null) queue.adoption.finish(false)
                queue
            }
            proxyEvent = null
            pollEvents = tunEvents
            proxyIngress.clear()
            pendingProxyOutput = 0
            runCatching(old.wake::close)
            android.util.Log.i("MeowzSharedVpn", "Proxy queue retired attachment=${old.attachment} reason=$reason")
            FaultDiagnostics.record(FaultProcess.VPN, FaultKind.PROXY_QUEUE_RETIRED, reason.code)
            proxyRetired(old)
        }
        synchronized(state) {
            // The initial queue follows the same adoption contract as replacements.
            proxyQueue?.takeIf { it.adoptionResult() == null }?.let { queue ->
                queue.adoption.finish(!retired && currentOwner() && queue.isCurrent())
            }
        }
        while (!retired && currentOwner()) {
            synchronized(state) {
                stagedProxy.adopt { replacement ->
                    if (retired || !currentOwner() || !replacement.isCurrent()) return@adopt false
                    // No poll uses the previous wake descriptor once this worker switches queues.
                    val replacementEvent = pollFd(replacement.wake.fileDescriptor).apply {
                        events = OsConstants.POLLIN.toShort()
                    }
                    proxyQueue?.wake?.let { runCatching(it::close) }
                    proxyQueue = replacement
                    proxyEvent = replacementEvent
                    pollEvents = tunEvents + replacementEvent
                    proxyIngress.clear()
                    pendingProxyOutput = 0
                    true
                }
            }
            val nextService = serviceSlots.reconcile()
            if (service !== nextService) {
                service = nextService
                serviceReady = service != null
            }
            ordinary?.checkLive()
            var ready = 0
            if (proxyQueue?.isCurrent() == false) discardProxy(ProxyQueueRetirement.UnderlayChanged)
            proxyQueue?.let { queue ->
                val interests = (if (pendingProxyOutput == 0) READABLE else 0) or
                    (if (proxyIngress.waiting) WRITABLE else 0)
                if (interests != 0) {
                    ready = MeowzAndroidCore.nativeArmHostedProxyPackets(queue.runTicket, queue.attachment, interests)
                    if (ready < 0) {
                        discardProxy(ProxyQueueRetirement.ArmRejected)
                        ready = 0
                    }
                }
            }
            if (retired || !currentOwner()) break
            val needsWrite = hostedReady || serviceReady || ordinaryReady || pendingOrdinaryFrame != null ||
                pendingProxyOutput > 0 || ready and READABLE != 0
            // The proxy queue cannot suspend reads for the RT and ordinary lanes.
            tunEvent.events = (OsConstants.POLLIN or
                (if (needsWrite) OsConstants.POLLOUT else 0)).toShort()
            val proxyCanRetry = proxyIngress.waiting && ready and WRITABLE != 0
            val queuePoll = proxyEvent
            poll(pollEvents, if (proxyCanRetry) 0 else -1)
            if (retired || !currentOwner()) break
            val stopped = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
            if (tunEvents.any { it.ready(stopped) }) error("An owned hosted VPN descriptor stopped")
            if (queuePoll?.ready(stopped) == true) discardProxy(ProxyQueueRetirement.WakeStopped)
            else if (proxyQueue?.isCurrent() == false) discardProxy(ProxyQueueRetirement.UnderlayChanged)
            if (hostEvent.ready(OsConstants.POLLIN)) {
                nonblocking { Os.read(hostEvent.fd, wakeBytes, 0, wakeBytes.size) }
                hostedReady = true
                service = serviceSlots.reconcile()
                serviceReady = service != null
                ordinaryReady = ordinary != null
            }
            proxyEvent?.takeIf { it.ready(OsConstants.POLLIN) }?.let {
                nonblocking { Os.read(it.fd, wakeBytes, 0, 8) }
            }
            if (proxyCanRetry) {
                proxyIngress.retry(::submitProxy)
                if (proxyIngress.rejected) discardProxy(ProxyQueueRetirement.SubmitRejected)
            }
            if (tunEvent.ready(OsConstants.POLLOUT)) {
                if (ordinary != null && (ordinaryReady || pendingOrdinaryFrame != null)) {
                    val frame = pendingOrdinaryFrame ?: ordinary.receive()
                    ordinaryReady = frame != null
                    val reply = frame?.let(ordinary::authorizedReply)
                    pendingOrdinaryFrame = if (reply != null && synchronized(state) { write(reply, reply.size) } == 0)
                        frame else null
                }
                if (hostedReady) hostedReady = when (session.writeNext(offer)) {
                    is HostedWrite.Written, HostedWrite.Dropped -> true
                    // A route lease can retire while the shared TUN is still
                    // valid. The SDK rejects writes under the retired lease;
                    // keep draining the proxy and wait for the host's handoff.
                    HostedWrite.NoPacket, HostedWrite.Detached -> false
                }
                if (serviceReady) serviceReady = when (synchronized(state) {
                    if (retired || !currentOwner()) ServicePortWrite.Denied else service?.dispatch()
                }) {
                    ServicePortWrite.Wrote, ServicePortWrite.WaitWritable -> true
                    else -> false
                }
                proxyQueue?.let { queue ->
                    if (pendingProxyOutput == 0 && ready and READABLE != 0) {
                        pendingProxyOutput = MeowzAndroidCore.nativeReadHostedProxyPacket(
                            queue.runTicket, queue.attachment, proxyOutput,
                        )
                    }
                    if (pendingProxyOutput > 0) {
                        val written = synchronized(state) {
                            if (queue.isCurrent()) write(proxyOutput, pendingProxyOutput) else -1
                        }
                        if (written != 0) pendingProxyOutput = 0
                    }
                    if (pendingProxyOutput < 0) discardProxy(ProxyQueueRetirement.ReadRejected)
                    else if (!queue.isCurrent()) discardProxy(ProxyQueueRetirement.UnderlayChanged)
                }
            }
            if (tunEvent.ready(OsConstants.POLLIN)) {
                val count = nonblocking { Os.read(tun.fileDescriptor, frame, 0, frame.size) }
                if (count > 0) forward(frame.copyOf(count), service, proxyIngress)
                if (proxyIngress.rejected) discardProxy(ProxyQueueRetirement.SubmitRejected)
            }
        }
    }

    private fun forward(packet: ByteArray, service: ServiceLane?, proxyIngress: HostedProxyIngress) {
        val route = hostedPacketRoute(packet, claimed, physicalDirect) {
            // The slot only claims reserved relay replies. The live SDK lane
            // still validates the reverse flow and its authenticated owner.
            serviceSlots.consumeReply(packet) {
                synchronized(state) {
                    if (!retired && currentOwner()) service?.reply(packet)
                }
            }
        } ?: return
        val managed = route == HostedPacketRoute.Managed
        // A socket owner query can cross Binder. Never make it while holding the
        // retire / write lock, and check the generation again before forwarding.
        val egress = hostedPacketEgress(managed, proxyConfigured, { permitProxy?.invoke(packet) != false }) {
            // An Android kernel Echo Reply has no TCP/UDP socket UID. Only
            // the paired request delivered by this RT actor can authorize it.
            echoReplies.consumeReply(packet) || permitRustTier?.invoke(packet) != false
        }
        val admission = if (!managed && proxyConfigured && egress == HostedPacketEgress.Discard)
            ordinary?.authorize(packet) else null
        synchronized(state) {
            if (retired || !currentOwner()) return@synchronized
            when {
                egress == HostedPacketEgress.RustTier -> session.submit(offer, packet)
                egress == HostedPacketEgress.Proxy -> proxyIngress.offer(packet, ::submitProxy)
                admission != null -> ordinary?.submit(packet, admission)
                else -> Unit
            }
        }
    }

    private fun submitProxy(packet: ByteArray): Int = synchronized(state) {
        val queue = proxyQueue ?: return@synchronized -1
        if (retired || !currentOwner() || !queue.isCurrent()) return@synchronized -1
        MeowzAndroidCore.nativeSubmitHostedProxyPacket(queue.runTicket, queue.attachment, packet, packet.size)
    }

    private companion object {
        const val READABLE = 1
        const val WRITABLE = 2

        fun pollFd(descriptor: FileDescriptor) = StructPollfd().apply { fd = descriptor }
        fun StructPollfd.ready(mask: Int) = revents.toInt() and mask != 0

        fun poll(events: Array<StructPollfd>, timeout: Int) {
            try {
                Os.poll(events, timeout)
            } catch (failure: ErrnoException) {
                if (failure.errno == OsConstants.EINTR) events.forEach { it.revents = 0 }
                else throw failure
            }
        }

        fun nonblocking(call: () -> Int): Int {
            while (true) {
                try {
                    return call()
                } catch (failure: ErrnoException) {
                    if (failure.errno == OsConstants.EAGAIN) return 0
                    if (failure.errno != OsConstants.EINTR) throw failure
                }
            }
        }
    }
}
