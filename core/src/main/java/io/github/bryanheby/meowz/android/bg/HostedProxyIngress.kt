package io.github.bryanheby.meowz.android.bg

/**
 * A full Core queue must not backpressure the single TUN reader, which also serves RT.
 * Hold one unaccepted proxy packet in FIFO order. Additional proxy packets can be
 * dropped at the IP boundary until the queue accepts it, without affecting other lanes.
 */
internal class HostedProxyIngress {
    private var pending: ByteArray? = null
    val waiting: Boolean get() = pending != null
    var rejected: Boolean = false
        private set

    fun offer(packet: ByteArray, submit: (ByteArray) -> Int) {
        if (pending != null || rejected) return
        val result = submit(packet)
        if (result == 0) pending = packet
        if (result < 0) rejected = true
    }

    fun retry(submit: (ByteArray) -> Int) {
        val packet = pending ?: return
        pending = null
        offer(packet, submit)
    }

    /** A packet retained for the old queue cannot be submitted under the new generation. */
    fun clear() {
        pending = null
        rejected = false
    }
}
