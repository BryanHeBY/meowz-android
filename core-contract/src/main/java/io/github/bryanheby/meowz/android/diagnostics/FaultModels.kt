package io.github.bryanheby.meowz.android.diagnostics

import java.time.Instant

enum class FaultProcess { UI, VPN, DAEMON }

enum class FaultKind {
    JVM_CRASH, NATIVE_CRASH, ANR, LOW_MEMORY, PROCESS_EXIT,
    VPN_BINDER_LOST, TUN_EXIT, NETWORK_CHANGE, PROXY_GROUP_REFRESH,
    PROXY_QUEUE_RETIRED, PROXY_QUEUE_RECOVERY, TUN_TRANSITION_FAILED,
}

enum class ProxyQueueRetirement(val code: Int) {
    UnderlayChanged(1), ArmRejected(2), WakeStopped(3), ReadRejected(4), SubmitRejected(5),
}

enum class ProxyQueueRecoveryEvent(val code: Int) {
    Started(1), Restored(2), Exhausted(3),
}

/** Stable, non-sensitive causes for the Android TUN coordinator's error report. */
enum class TunTransitionFailure(val code: Int) {
    VpnPermission(1), RouteInstall(2), InstallationMissing(3), PhysicalChanged(4),
    RetirementUnconfirmed(5), RollbackFailed(6), NativeRejected(7), PreflightFailed(8),
    AddressConflict(9), RouteAcknowledgementRejected(10);

    companion object {
        fun from(code: String): TunTransitionFailure? = when (code) {
            "android_vpn_permission" -> VpnPermission
            "route_install_failed" -> RouteInstall
            "android_installation_missing" -> InstallationMissing
            "physical_changed", "physical_unavailable" -> PhysicalChanged
            "retirement_unconfirmed" -> RetirementUnconfirmed
            "recovery_failed" -> RollbackFailed
            "native_installation_rejected" -> NativeRejected
            "native_route_ack_rejected" -> RouteAcknowledgementRejected
            "tun_preflight_failed" -> PreflightFailed
            "physical_lan_conflict", "rusttier_address_lan_conflict", "transport_overlap" -> AddressConflict
            else -> null
        }
    }
}

data class FaultEvent(
    val time: Long,
    val process: FaultProcess,
    val kind: FaultKind,
    val code: Int = 0,
    val pid: Int = 0,
)

/** Only fixed event labels and numbers. No exception messages, addresses or profile data. */
fun faultReport(events: List<FaultEvent>): String = buildString {
    appendLine("meowz-android fault diagnostics v1")
    for (event in events) {
        append("${Instant.ofEpochMilli(event.time)}  ${event.process}  ${event.kind}  code=${event.code}  pid=${event.pid}")
        val cause = when (event.kind) {
            FaultKind.PROXY_QUEUE_RETIRED -> ProxyQueueRetirement.entries.firstOrNull { it.code == event.code }?.name
            FaultKind.PROXY_QUEUE_RECOVERY -> ProxyQueueRecoveryEvent.entries.firstOrNull { it.code == event.code }?.name
            FaultKind.TUN_TRANSITION_FAILED -> TunTransitionFailure.entries.firstOrNull { it.code == event.code }?.name
            else -> null
        }
        if (cause != null) append("  cause=$cause")
        appendLine()
    }
}
