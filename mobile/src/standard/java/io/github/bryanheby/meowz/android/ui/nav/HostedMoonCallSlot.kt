package io.github.bryanheby.meowz.android.ui.nav

/** One outstanding hosted call on the main thread. A replaced call cannot consume this slot. */
internal class HostedMoonCallSlot<T : Any> {
    var active: T? = null
        private set

    fun start(call: T) {
        check(active == null)
        active = call
    }

    fun clear(call: T): Boolean {
        if (active !== call) return false
        active = null
        return true
    }

    fun finish(call: T, result: HostedMoonResult?): HostedMoonResult? {
        if (!clear(call)) return null
        return result ?: HostedMoonResult.Failed(HostedMoonFailure.NoReceipt)
    }
}
