package io.github.bryanheby.meowz.android.diagnostics

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FaultDiagnosticsTest {
    @Test
    fun `exit history separates processes and does not label user kills as crashes`() {
        val pkg = "io.github.example"
        assertNull(faultFromExit(pkg, "$pkg:other", 1, ApplicationExitInfo.REASON_CRASH, 8))
        assertNull(faultFromExit(pkg, pkg, 0, ApplicationExitInfo.REASON_CRASH, 8))
        for ((reason, expected) in listOf(
            ApplicationExitInfo.REASON_CRASH to FaultKind.JVM_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE to FaultKind.NATIVE_CRASH,
            ApplicationExitInfo.REASON_ANR to FaultKind.ANR,
            ApplicationExitInfo.REASON_LOW_MEMORY to FaultKind.LOW_MEMORY,
            ApplicationExitInfo.REASON_USER_REQUESTED to FaultKind.PROCESS_EXIT,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED to FaultKind.PROCESS_EXIT,
        )) {
            assertEquals(FaultEvent(1, FaultProcess.UI, expected, reason, 8), faultFromExit(pkg, pkg, 1, reason, 8))
            assertEquals(FaultEvent(1, FaultProcess.VPN, expected, reason, 8), faultFromExit(pkg, "$pkg:vpn", 1, reason, 8))
        }
    }

    @Test
    fun `export contains only fixed labels and numeric fields`() {
        assertEquals(
            "meowz-android fault diagnostics v1\n1970-01-01T00:00:00.001Z  VPN  TUN_EXIT  code=2  pid=8\n",
            faultReport(listOf(FaultEvent(1, FaultProcess.VPN, FaultKind.TUN_EXIT, 2, 8))),
        )
    }

    @Test
    fun `proxy queue and tun transition exports name only their recorded cause`() {
        assertEquals(
            "meowz-android fault diagnostics v1\n" +
                "1970-01-01T00:00:00.001Z  VPN  PROXY_QUEUE_RETIRED  code=1  pid=8  cause=UnderlayChanged\n" +
                "1970-01-01T00:00:00.002Z  VPN  PROXY_QUEUE_RECOVERY  code=2  pid=8  cause=Restored\n" +
                "1970-01-01T00:00:00.003Z  VPN  TUN_TRANSITION_FAILED  code=6  pid=8  cause=RollbackFailed\n" +
                "1970-01-01T00:00:00.004Z  VPN  PROXY_QUEUE_RETIRED  code=99  pid=8\n",
            faultReport(listOf(
                FaultEvent(1, FaultProcess.VPN, FaultKind.PROXY_QUEUE_RETIRED, ProxyQueueRetirement.UnderlayChanged.code, 8),
                FaultEvent(2, FaultProcess.VPN, FaultKind.PROXY_QUEUE_RECOVERY, ProxyQueueRecoveryEvent.Restored.code, 8),
                FaultEvent(3, FaultProcess.VPN, FaultKind.TUN_TRANSITION_FAILED, TunTransitionFailure.RollbackFailed.code, 8),
                FaultEvent(4, FaultProcess.VPN, FaultKind.PROXY_QUEUE_RETIRED, 99, 8),
            )),
        )
        assertEquals(TunTransitionFailure.PhysicalChanged, TunTransitionFailure.from("physical_changed"))
        assertNull(TunTransitionFailure.from("superseded"))
    }
}
