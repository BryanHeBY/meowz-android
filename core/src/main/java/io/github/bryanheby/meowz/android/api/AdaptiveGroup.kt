package io.github.bryanheby.meowz.android.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class AdaptiveGroupStatus(val members: List<AdaptiveMember>)

@Serializable
data class AdaptiveMember(
    val name: String,
    val share: Double? = null,
    val udpShare: Double? = null,
    val available: Boolean? = null,
    val udpAvailable: Boolean? = null,
) {
    val tcpFraction: Float? get() = share.normalizedFraction()
    val udpFraction: Float? get() = udpShare.normalizedFraction()
}

private fun Double?.normalizedFraction(): Float? =
    this?.takeIf { it.isFinite() && it in 0.0..1.0 }?.toFloat()

@Serializable
data class AdaptiveSpeedResult(
    val mbps: Double,
    val applied: Boolean,
    val bytes: Long = 0,
    val timeLimited: Boolean = false,
    val elapsedMs: Double? = null,
    val setupMs: Double? = null,
)

const val BOUNDED_SPEED_MAX_STEPS = 4
const val BOUNDED_SPEED_TOTAL_MS = 60_000L

@Serializable
data class BoundedAdaptiveSpeedReceipt(
    val member: String,
    val direction: String,
    val httpStatus: Int,
    val bodyOutcome: String,
    val runId: String,
    val stepIndex: Int,
    val bytes: Long,
    val elapsedMs: Double,
    val applied: Boolean,
    val acknowledgedBytes: Long? = null,
) {
    internal fun verify(
        expectedMember: String,
        expectedDirection: String,
        expectedRun: String,
        expectedIndex: Int,
        limit: Long,
    ) {
        require(member == expectedMember && direction == expectedDirection)
        require(runId == expectedRun && stepIndex == expectedIndex)
        require(httpStatus in 200..299 && bytes in 0L..limit)
        require(elapsedMs.isFinite() && elapsedMs >= 0)
        if (expectedDirection == "download") {
            require(acknowledgedBytes == null)
        } else {
            require(bodyOutcome == "complete" && acknowledgedBytes == limit)
        }
        when (bodyOutcome) {
            "complete" -> {
                require(bytes == limit && elapsedMs > 0 && (bytes * 8.0 / elapsedMs / 1000).isFinite())
                require(expectedDirection != "download" || httpStatus !in setOf(204, 205, 206))
            }
            "short" -> require(bytes in 1L until limit && !applied && httpStatus !in setOf(204, 205, 206))
            "empty" -> require(bytes == 0L && !applied && httpStatus != 206)
            else -> error("Unrecognized speed body outcome")
        }
    }

    fun asCompleteResult() = AdaptiveSpeedResult(
        mbps = bytes * 8.0 / elapsedMs / 1000, applied = applied, bytes = bytes, elapsedMs = elapsedMs
    )
}

enum class AdaptiveSpeedFailure {
    Busy,
    Cancelled,
    Conflict,
    SetupTimeout,
    TransferTimeout,
    ReceiptTimeout,
    UploadTimeout,
    ControllerTimeout,
    SiteRejected,
    Other,
}

fun MeowzAndroidApiException.adaptiveSpeedFailure(): AdaptiveSpeedFailure {
    if (this is MeowzAndroidApiException.Unreachable &&
        (cause is java.net.SocketTimeoutException || cause is java.io.InterruptedIOException)
    ) return AdaptiveSpeedFailure.ControllerTimeout
    if (this !is MeowzAndroidApiException.Http) return AdaptiveSpeedFailure.Other

    val detail = errorBody?.trim().orEmpty()
    val key = speedErrorCode ?: if (detail.startsWith("{")) {
        runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(detail).jsonObject["code"]?.jsonPrimitive?.content
        }.getOrNull()
    } else detail
    return when (code) {
        409 -> when (key) {
            "busy", "another speed test is active" -> AdaptiveSpeedFailure.Busy
            "cancelled", "speed test cancelled" -> AdaptiveSpeedFailure.Cancelled
            else -> AdaptiveSpeedFailure.Conflict
        }
        502, 504 -> when (key) {
            "setup_timeout", "speed test setup timed out" -> AdaptiveSpeedFailure.SetupTimeout
            "transfer_timeout", "speed test request timed out", "speed test response timed out" ->
                AdaptiveSpeedFailure.TransferTimeout
            "receipt_timeout" -> AdaptiveSpeedFailure.ReceiptTimeout
            "speed test upload timed out" -> AdaptiveSpeedFailure.UploadTimeout
            "site_rejected" -> AdaptiveSpeedFailure.SiteRejected
            else -> if (detail.matches(Regex("speed test unexpected HTTP status [1-5][0-9]{2}"))) {
                AdaptiveSpeedFailure.SiteRejected
            } else if (code == 504) {
                AdaptiveSpeedFailure.ControllerTimeout
            } else {
                AdaptiveSpeedFailure.Other
            }
        }
        else -> AdaptiveSpeedFailure.Other
    }
}
