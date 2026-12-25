package io.github.bryanheby.meowz.android.bg

import androidx.annotation.Keep
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Only its enclosing TUN actor may submit or deliver frames. */
@Keep
internal class HostedOrdinaryLane private constructor(
    private val local: Inet4Address,
    private val owner: (TunFlowTuple) -> AppIdentity?,
    private val bind: (Int) -> Boolean,
    private val wake: () -> Unit,
) : Closeable {
    data class AppIdentity(val uid: Int, val packageName: String)

    private val retired = AtomicBoolean()
    private val failed = AtomicBoolean()
    private val prepared = AtomicBoolean()
    private val entered = CountDownLatch(1)
    private val claims = mutableMapOf<FlowKey, AppIdentity>()
    private val handle = nativeOpen(this)
    // lwIP retains process-global half-closed TCP state after a reader
    // retires. Never let its old virtual endpoints match a later reader.
    private val stackAddress = ordinaryStackAddress(handle)
    private val worker = Thread({
        try {
            nativeRun(handle)
        } finally {
            if (!retired.get()) {
                failed.set(true)
                signal()
            }
            entered.countDown()
        }
    }, "MeowZ protected ordinary egress")

    private var started = false

    fun start(): Boolean {
        check(!started)
        worker.start()
        started = true
        return entered.await(2, TimeUnit.SECONDS) && prepared.get() && !failed.get() && !retired.get()
    }

    fun checkLive() {
        check(!failed.get()) { "The protected ordinary egress worker stopped" }
    }

    fun authorize(packet: ByteArray): Pair<FlowKey, AppIdentity>? {
        if (retired.get()) return null
        val tuple = ordinaryIpv4Tuple(packet) ?: return null
        if (InetAddress.getByAddress(tuple.source) != local ||
            !ordinaryIpv4Destination(tuple.destination, tuple.destinationPort)) return null
        return key(tuple) to (owner(tuple) ?: return null)
    }

    fun submit(packet: ByteArray, admission: Pair<FlowKey, AppIdentity>) {
        val (key, identity) = admission
        val previous = claims[key]
        if (previous != null && previous != identity) return
        if (previous == null && claims.size >= MAX_CLAIMS) return
        val address = stackAddress ?: return
        if (!retired.get() && nativeSubmit(handle, ordinaryReaddress(packet, source = true, address))) {
            claims[key] = identity
        }
    }

    fun receive(): ByteArray? = if (retired.get()) null else nativeReceive(handle)

    fun authorizedReply(packet: ByteArray): ByteArray? {
        if (retired.get()) return null
        val address = stackAddress ?: return null
        val reply = ordinaryIpv4Tuple(packet) ?: return null
        if (!reply.destination.contentEquals(address)) return null
        val original = TunFlowTuple(
            reply.protocol, local.address, reply.destinationPort, reply.source, reply.sourcePort,
        )
        val expected = claims[key(original)] ?: return null
        return if (owner(original) == expected) ordinaryReaddress(packet, source = false, local.address) else null
    }

    fun retire() {
        if (retired.compareAndSet(false, true)) nativeStop(handle)
    }

    override fun close() {
        retire()
        if (started) worker.join()
        nativeClose(handle)
        claims.clear()
    }

    @Keep
    private fun bindSocket(fd: Int): Boolean = !retired.get() && bind(fd) && !retired.get()

    @Keep
    private fun signal() = wake()

    @Keep
    private fun ready() {
        prepared.set(true)
        entered.countDown()
    }

    data class FlowKey(
        val protocol: Int, val source: InetAddress, val sourcePort: Int,
        val destination: InetAddress, val destinationPort: Int,
    )

    companion object {
        // Keep history for this reader. A reused tuple must not transfer a
        // still-live worker or a queued reply to a different Android UID.
        private const val MAX_CLAIMS = 8192
        private val loaded by lazy { runCatching { System.loadLibrary("meowz_hosted_ordinary") }.isSuccess }
        val available get() = loaded

        fun open(
            local: Inet4Address,
            owner: (TunFlowTuple) -> AppIdentity?,
            bind: (Int) -> Boolean,
            wake: () -> Unit,
        ): HostedOrdinaryLane? {
            if (!available) return null
            val lane = HostedOrdinaryLane(local, owner, bind, wake)
            if (lane.stackAddress != null) return lane
            if (lane.handle > 0) lane.close()
            return null
        }

        private fun key(tuple: TunFlowTuple) = FlowKey(
            tuple.protocol, InetAddress.getByAddress(tuple.source), tuple.sourcePort,
            InetAddress.getByAddress(tuple.destination), tuple.destinationPort,
        )

        @JvmStatic private external fun nativeOpen(callback: HostedOrdinaryLane): Long
        @JvmStatic private external fun nativeRun(handle: Long): Int
        @JvmStatic private external fun nativeSubmit(handle: Long, packet: ByteArray): Boolean
        @JvmStatic private external fun nativeReceive(handle: Long): ByteArray?
        @JvmStatic private external fun nativeStop(handle: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
    }
}
