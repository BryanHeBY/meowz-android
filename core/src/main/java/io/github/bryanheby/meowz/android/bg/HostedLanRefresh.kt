package io.github.bryanheby.meowz.android.bg

import kotlinx.coroutines.delay

internal enum class HostedLanRefreshOutcome {
    Applied,
    RetryableFailed,
    TerminalFailed,
    Superseded,
}

/**
 * Coalesces bursts of Android link-property updates and retries transient TUN
 * rebuild failures with bounded exponential backoff before surfacing an error.
 */
internal class HostedLanRefreshCoordinator(
    private val settleDelayMs: Long = 250L,
    private val retryBaseDelayMs: Long = 300L,
    private val maxAttempts: Int = 3,
) {
    init {
        require(settleDelayMs >= 0L)
        require(retryBaseDelayMs >= 0L)
        require(maxAttempts >= 1)
    }

    suspend fun run(
        isCurrent: () -> Boolean,
        refresh: suspend (isFinalAttempt: Boolean) -> HostedLanRefreshOutcome,
    ): HostedLanRefreshOutcome {
        if (!isCurrent()) return HostedLanRefreshOutcome.Superseded
        if (settleDelayMs > 0L) delay(settleDelayMs)
        for (attempt in 1..maxAttempts) {
            if (!isCurrent()) return HostedLanRefreshOutcome.Superseded
            val outcome = refresh(attempt == maxAttempts)
            if (outcome != HostedLanRefreshOutcome.RetryableFailed) return outcome
            if (attempt < maxAttempts) {
                val backoffMs = retryBaseDelayMs * (1L shl (attempt - 1).coerceAtMost(3))
                if (backoffMs > 0L) delay(backoffMs)
            }
        }
        return HostedLanRefreshOutcome.RetryableFailed
    }
}

internal fun isRetryableHostedLanFailure(code: String, permissionGranted: Boolean): Boolean = when (code) {
    "route_install_failed", "recovery_failed" -> true
    "android_vpn_permission" -> permissionGranted
    else -> false
}

internal fun classifyHostedPreflightFailure(
    conflictCode: String?,
    hasRustTierRoute: Boolean,
    hasApprovedOffer: Boolean,
    proxyChanging: Boolean,
): HostedModeCoordinator.Failure {
    val code = conflictCode ?: "tun_preflight_failed"
    val channel = when {
        code == "rusttier_address_lan_conflict" -> HostedModeCoordinator.Channel.RustTier
        !hasRustTierRoute && !hasApprovedOffer -> HostedModeCoordinator.Channel.Proxy
        !hasApprovedOffer && proxyChanging -> HostedModeCoordinator.Channel.Proxy
        else -> HostedModeCoordinator.Channel.RustTier
    }
    return HostedModeCoordinator.Failure(channel, code)
}
