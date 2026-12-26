package io.github.bryanheby.meowz.android.ui.nav

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One outstanding hosted call on the main thread. A replaced call cannot consume this slot. */
internal class HostedMoonCallSlot<T : Any> {
    var active: T? = null
        private set
    private var deadline: Job? = null

    fun start(call: T) {
        check(active == null)
        active = call
    }

    // One timer for the entire world. The Binder worker may be blocked, so a
    // timeout inside that worker would leave the SDK's next probe locked out.
    fun startProbe(call: T, main: CoroutineScope, onDeadline: (T) -> Unit) {
        start(call)
        deadline = main.launch {
            delay(HostedMoonProbeTicket.TIMEOUT_MS)
            if (active === call) onDeadline(call)
        }
    }

    fun clear(call: T): Boolean {
        if (active !== call) return false
        active = null
        deadline?.cancel()
        deadline = null
        return true
    }

    fun finish(call: T, result: HostedMoonResult?): HostedMoonResult? {
        if (!clear(call)) return null
        return result ?: HostedMoonResult.Failed(HostedMoonFailure.NoReceipt)
    }
}
