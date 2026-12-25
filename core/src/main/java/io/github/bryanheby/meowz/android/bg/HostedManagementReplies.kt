package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.CompletableDeferred

/** Per hosted owner. Matching requests wait independently without consuming each other's replies. */
internal class HostedManagementReplies<T : Any> {
    internal data class Ticket(val epoch: Long, val token: Long)

    internal class Pending<T : Any> internal constructor(val epoch: Long) {
        internal val early = linkedMapOf<Ticket, T>()
    }

    private val sending = mutableSetOf<Pending<T>>()
    private val waiting = mutableMapOf<Ticket, CompletableDeferred<T?>>()

    @Synchronized
    fun begin(epoch: Long): Pending<T> = Pending<T>(epoch).also { sending.add(it) }

    @Synchronized
    fun attach(pending: Pending<T>, token: Long): CompletableDeferred<T?>? {
        if (!sending.remove(pending)) return null
        val ticket = Ticket(pending.epoch, token)
        if (ticket in waiting) return null
        val early = pending.early.remove(ticket)
        pending.early.clear()
        return CompletableDeferred<T?>().also { reply ->
            waiting[ticket] = reply
            if (early != null) reply.complete(early)
        }
    }

    @Synchronized
    fun publish(epoch: Long, token: Long, kind: String, reply: T) {
        // Progress is handed to the SDK progress observer when capability is admitted.
        // It never resolves the terminal waiter, including on terminal-only SDKs.
        if (kind == "moon_speed_progress") return
        val ticket = Ticket(epoch, token)
        val wanted = waiting[ticket]
        if (wanted != null) {
            wanted.complete(reply)
        } else {
            for (pending in sending) {
                if (pending.epoch == epoch && pending.early.size < 8) pending.early.putIfAbsent(ticket, reply)
            }
        }
    }

    @Synchronized
    fun finish(pending: Pending<T>, token: Long?, reply: CompletableDeferred<T?>?) {
        if (sending.remove(pending)) pending.early.clear()
        if (token == null || reply == null) return
        val ticket = Ticket(pending.epoch, token)
        if (waiting[ticket] === reply) waiting.remove(ticket)
        reply.complete(null)
    }

    @Synchronized
    fun invalidate() {
        sending.forEach { it.early.clear() }
        sending.clear()
        val retired = waiting.values.toList()
        waiting.clear()
        retired.forEach { it.complete(null) }
    }
}
