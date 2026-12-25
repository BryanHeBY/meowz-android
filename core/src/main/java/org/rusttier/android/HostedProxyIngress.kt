package org.rusttier.android

/**
 * A full Core queue must not backpressure the single TUN reader, which also serves RT.
 * Hold one unaccepted proxy packet in FIFO order. Additional proxy packets can be
 * dropped at the IP boundary until the queue accepts it, without affecting other lanes.
 */
internal class HostedProxyIngress {
    private var pending: ByteArray? = null
    val waiting: Boolean get() = pending != null

    fun offer(packet: ByteArray, submit: (ByteArray) -> Int) {
        if (pending == null && submit(packet) == 0) pending = packet
    }

    fun retry(submit: (ByteArray) -> Int) {
        pending = pending?.takeIf { submit(it) == 0 }
    }

    /** A packet retained for the old queue cannot be submitted under the new generation. */
    fun clear() { pending = null }
}
