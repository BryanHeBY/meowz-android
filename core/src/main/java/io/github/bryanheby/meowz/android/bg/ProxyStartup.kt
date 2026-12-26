package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.CancellationException

/** Engine-only failures. Never treat a revoked permission or failed TUN as rejected YAML. */
internal class ProxyStartupFailure(val startupFailed: Boolean, cause: Exception? = null) :
    IllegalStateException("Proxy activation failed", cause)

internal suspend fun <Profile : Any> startCheckedProxy(
    candidate: Profile,
    validate: suspend (Profile) -> Boolean,
    current: (Profile) -> Boolean,
    start: suspend (Profile) -> Unit,
    retire: suspend () -> Boolean,
    restore: suspend (startupFailed: Boolean) -> Profile?,
): Profile {
    suspend fun launch(profile: Profile) {
        check(current(profile))
        try {
            start(profile)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw ProxyStartupFailure(true, failure)
        }
        check(current(profile))
    }
    val failure = if (!validate(candidate)) ProxyStartupFailure(false) else try {
        launch(candidate)
        return candidate
    } catch (failed: ProxyStartupFailure) {
        if (!retire()) throw failed
        failed
    }
    if (!current(candidate)) throw failure
    // Restore is a compare-and-set on the refused revision. The caller
    // validates the last applied bytes before replacing the selected body.
    val restored = restore(failure.startupFailed) ?: throw failure
    launch(restored)
    return restored
}
