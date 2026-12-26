package io.github.bryanheby.meowz.android.bg

internal fun supportsHostedRoutes(sdk: Int): Boolean = sdk >= 33

/** Owned by the VPN Main dispatcher; only the TUN driver reports actual installation. */
internal class HostedModeCoordinator {
    data class Mode(val proxy: Boolean = false, val rustTier: ULong? = null) {
        val hasTun get() = proxy || rustTier != null
    }

    data class Request(val generation: Long, val desired: Mode)
    data class Review(val id: String, val network: ULong, val failure: String? = null)

    enum class Phase { Idle, Preparing, AwaitingSignature, AwaitingReview, HandingOff, Applied, Rejected, Unknown, Revoked }
    enum class Channel { Proxy, RustTier, System }
    enum class Outcome { Applied, Waiting, Superseded, Revoked, Failed }

    data class Failure(val channel: Channel, val code: String)

    @Volatile var request = Request(0, Mode())
        private set
    var actual = Mode()
        private set
    var phase = Phase.Idle
        private set
    var installationGeneration: Long? = null
        private set
    var installationSequence: Long? = null
        private set
    var installationCameFromRecovery = false
        private set
    var review: Review? = null
        private set
    private var installationCounter = 0L
    var systemFailure: String? = null
        private set
    var proxyFailure: String? = null
        private set
    var rustTierFailure: String? = null
        private set

    fun requestProxy(enabled: Boolean): Request = change(request.desired.copy(proxy = enabled), Channel.Proxy)
    fun requestRustTier(network: ULong?): Request = change(request.desired.copy(rustTier = network), Channel.RustTier)

    fun openReview(id: String, network: ULong): Request {
        review = Review(id, network)
        return requestRustTier(network)
    }

    fun ownsReview(id: String, network: ULong): Boolean =
        review?.let { it.id == id && it.network == network } == true

    fun closeReview(id: String, network: ULong): Boolean {
        if (!ownsReview(id, network)) return false
        review = null
        return true
    }

    fun failReview(candidate: Request, code: String) {
        val shown = review ?: return
        if (current(candidate) && candidate.desired.rustTier == shown.network && actual.rustTier != shown.network) {
            review = shown.copy(failure = code)
        }
    }

    private fun change(mode: Mode, channel: Channel): Request {
        request = Request(request.generation + 1, mode)
        phase = Phase.Preparing
        systemFailure = null
        if (channel == Channel.Proxy) proxyFailure = null else rustTierFailure = null
        return request
    }

    fun current(candidate: Request): Boolean = request === candidate

    /** A saved intent or a previous installation cannot stand in for a live reader. */
    fun readerMode(installation: Mode?, proxyReady: Boolean, rustTierReady: Boolean): Mode {
        if (installation == null || installation != actual || installationGeneration == null ||
            phase in setOf(Phase.HandingOff, Phase.Unknown, Phase.Revoked)
        ) return Mode()
        return Mode(actual.proxy && proxyReady, actual.rustTier.takeIf { rustTierReady })
    }

    /** Never retain a dual installation just because the survivor no longer has a safe scope. */
    fun mustWithdrawBoth(candidate: Request, unsafe: Channel): Boolean {
        if (!current(candidate) || !actual.proxy || actual.rustTier == null) return false
        return when (unsafe) {
            Channel.Proxy -> candidate.desired == Mode(proxy = true)
            Channel.RustTier -> candidate.desired == Mode(rustTier = actual.rustTier)
            Channel.System -> false
        }
    }

    fun phase(candidate: Request, value: Phase) {
        if (current(candidate)) phase = value
    }

    fun installed(candidate: Request, mode: Mode, recovery: Boolean = false): Boolean {
        if (!current(candidate) || (mode.hasTun && phase in setOf(Phase.Unknown, Phase.Revoked))) return false
        actual = mode
        installationGeneration = candidate.generation.takeIf { mode.hasTun }
        installationSequence = if (mode.hasTun) ++installationCounter else null
        installationCameFromRecovery = recovery && mode.hasTun
        if (!recovery) {
            if (mode.proxy == candidate.desired.proxy) proxyFailure = null
            if (mode.rustTier == candidate.desired.rustTier) rustTierFailure = null
            if (mode == candidate.desired) systemFailure = null
        }
        return true
    }

    /** A repeated request can accept an unchanged live installation, without
     * manufacturing a new sequence or acknowledging an unrelated generation. */
    fun confirmExisting(candidate: Request, readers: Mode) {
        if (current(candidate) && readers == actual && actual == candidate.desired &&
            installationSequence != null && phase !in setOf(Phase.Unknown, Phase.Revoked)
        ) installationGeneration = candidate.generation
    }

    fun outcome(candidate: Request, readers: Mode, permission: Boolean): Outcome = when {
        !permission || phase == Phase.Revoked -> Outcome.Revoked
        request.generation != candidate.generation -> Outcome.Superseded
        phase in setOf(Phase.Rejected, Phase.Unknown) -> Outcome.Failed
        !current(candidate) -> Outcome.Superseded
        phase != Phase.Applied -> Outcome.Waiting
        readers != actual || actual != candidate.desired -> Outcome.Failed
        actual.hasTun && (installationGeneration != candidate.generation || installationSequence == null) -> Outcome.Failed
        else -> Outcome.Applied
    }

    fun retirementUnconfirmed() {
        actual = Mode()
        installationGeneration = null
        installationSequence = null
        installationCameFromRecovery = false
        phase = Phase.Unknown
        systemFailure = "retirement_unconfirmed"
    }

    fun reject(candidate: Request, failure: Failure, rollbackDesired: Boolean = true) {
        if (!current(candidate) || phase == Phase.Revoked || phase == Phase.Unknown) return
        phase = Phase.Rejected
        when (failure.channel) {
            Channel.Proxy -> {
                proxyFailure = failure.code
                if (rollbackDesired) request = request.copy(desired = request.desired.copy(proxy = actual.proxy))
            }
            Channel.RustTier -> {
                rustTierFailure = failure.code
                if (rollbackDesired) request = request.copy(desired = request.desired.copy(rustTier = actual.rustTier))
            }
            Channel.System -> {
                systemFailure = failure.code
                proxyFailure = failure.code.takeIf { request.desired.proxy }
                rustTierFailure = failure.code.takeIf { request.desired.rustTier != null }
                if (rollbackDesired) request = request.copy(desired = actual)
            }
        }
    }

    fun revoke() {
        request = Request(request.generation + 1, Mode())
        phase = Phase.Revoked
        actual = Mode()
        installationGeneration = null
        installationSequence = null
        installationCameFromRecovery = false
        review = null
        proxyFailure = null
        rustTierFailure = null
    }
}
