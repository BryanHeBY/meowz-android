package io.github.bryanheby.meowz.android.ui.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostedMoonDiagnosticWireTest {
    private val request = HostedMoonRequest(
        "request-1",
        HostedMoonDiagnosticsAuthority(HostedMoonProbeScope(1, 2, 3, 4), "1122334455000005"),
        HostedMoonTarget("0000103030303030", 2, "1133445566", "tcp://moon-qa.test:19994"),
        HostedMoonAction.Latency,
    )

    @Test
    fun terminalFailuresStayDistinctWithoutMeasurement() {
        for ((error, expected) in mapOf(
            "dns-failed" to HostedMoonFailure.DnsFailed,
            "unauthorized" to HostedMoonFailure.Denied,
            "unsupported" to HostedMoonFailure.Unsupported,
            "timeout" to HostedMoonFailure.Timeout,
            "retired" to HostedMoonFailure.Retired,
            "unconfirmed" to HostedMoonFailure.Unconfirmed,
            "unknown" to HostedMoonFailure.Unavailable,
        )) {
            assertEquals(
                HostedMoonResult.Failed(expected),
                HostedMoonDiagnosticWire.decode(request, """{"ok":false,"error":"$error"}"""),
            )
        }
    }

    @Test
    fun localMembershipEvidenceIsBoundToTheCurrentProbe() {
        val result = """{"ok":false,"error":"unauthorized","diagnostic":"local_probe_membership_unconfirmed",
            "requestId":"request-1","ownerInstallationSequence":4}"""
        val generic = HostedMoonResult.Failed(HostedMoonFailure.Denied)
        assertEquals(generic.copy(localMembershipUnconfirmed = true), HostedMoonDiagnosticWire.decode(request, result))
        assertNull(HostedMoonDiagnosticWire.decode(request, result.replace("request-1", "request-0")))
        assertNull(HostedMoonDiagnosticWire.decode(request, result.replace(":4}", ":3}")))
        assertNull(HostedMoonDiagnosticWire.decode(request, result.replace(":4}", ":null}")))
        val speed = request.copy(action = HostedMoonAction.Both)
        assertEquals(generic, HostedMoonDiagnosticWire.decode(speed, result))
        assertEquals(generic, HostedMoonDiagnosticWire.decode(request, result.replace("local_probe_membership_unconfirmed", "unknown")))
        assertEquals(generic, HostedMoonDiagnosticWire.decode(request, result.replace("unauthorized", "permission_denied")))
    }

    @Test
    fun hostnameProbeRequiresAnExactInstallRequestAndSignedEndpoint() {
        val installation = request.authority.scope.installationSequence
        val reply = """{"ok":true,"value":{"requestId":"request-1","ownerInstallationSequence":$installation,"result":{
            "target":{"world":"0000103030303030","revision":"2","root":"1133445566","network":"1122334455000005",
                "endpoint":"tcp://moon-qa.test:19994"},
            "kind":"probe_moon","state":"verified","elapsedMs":17}}}"""
        assertEquals(HostedMoonResult.Latency(17), HostedMoonDiagnosticWire.decode(request, reply))
        assertNull(HostedMoonDiagnosticWire.decode(request, reply.replace("request-1", "request-0")))
        val wrongInstallation = reply.replace("$installation,", "${installation + 1},")
        assertNull(HostedMoonDiagnosticWire.decode(request, wrongInstallation))
        assertNull(HostedMoonDiagnosticWire.decode(request, reply.replace("moon-qa.test", "moon-absent.test")))
        assertEquals(
            HostedMoonResult.Failed(HostedMoonFailure.Unconfirmed),
            HostedMoonDiagnosticWire.decode(request, reply.replace("17", """ "17" """)),
        )
    }

    @Test
    fun currentTerminalSeparatesConnectFailureAndNoReply() {
        val report = """{"schemaVersion":1,"transport":"moon","terminal":{
            "requestId":"80d46766-c235-4ad4-8c5f-29b7da9bce8a","action":"Probe","phase":"connect",
            "outcome":"Unavailable","connectError":{"kind":"network-unreachable","rawOsError":101}}}"""
        val reply = """{"ok":false,"error":"unavailable","requestId":"request-1","ownerInstallationSequence":4,
            "terminalDiagnostics":$report}"""
        val failure = HostedMoonDiagnosticWire.decode(request, reply) as HostedMoonResult.Failed
        assertEquals(HostedMoonFailure.ConnectFailed, failure.reason)
        assertNull(HostedMoonDiagnosticWire.decode(request, reply.replace("request-1", "request-0")))
        assertEquals(HostedMoonResult.Failed(HostedMoonFailure.NoReceipt),
            HostedMoonDiagnosticWire.decode(request, """{"ok":false,"error":"no-receipt"}"""))
    }

    @Test
    fun zeroTransferRequiresTheSameConfirmedDirectionAndDuration() {
        val download = request.copy(action = HostedMoonAction.Download)
        val reply = """{"ok":true,"value":{"requestId":"request-1","ownerInstallationSequence":4,"result":{
            "target":{"world":"0000103030303030","revision":"2","root":"1133445566","network":"1122334455000005",
                "endpoint":"tcp://moon-qa.test:19994"},
            "kind":"measure_moon_speed","state":"complete","download":{"bytesReceived":0,"durationMs":1000}},
            "terminalDiagnostics":{"schemaVersion":1,"transport":"moon","terminal":{
                "requestId":"80d46766-c235-4ad4-8c5f-29b7da9bce8a","action":"Download","outcome":"Complete",
                "phase":"measurement","downloadBytesReceived":0,"downloadDurationMs":1000}}}}"""
        val result = HostedMoonDiagnosticWire.decode(download, reply) as HostedMoonResult.Speed
        assertEquals(0L, result.download?.bytesReceived)
        assertNull(result.upload)
        assertNull(result.latencyMs)
        val invalid = reply.replace(""" "downloadBytesReceived":0 """.trim(), """ "downloadBytesReceived":1 """.trim())
        val bad = HostedMoonDiagnosticWire.decode(download, invalid)
        assertEquals(HostedMoonFailure.MeasurementUnconfirmed, (bad as HostedMoonResult.Failed).reason)
    }

    @Test
    fun speedRequestEncodesSelectedDurationMsWhileLatencyProbeOmitsIt() {
        val probeJson = HostedMoonDiagnosticWire.encode(request, cancel = false)
        org.junit.Assert.assertFalse(probeJson.contains("durationMs"))

        for (ms in listOf(2_000, 5_000, 10_000)) {
            val speedJson = HostedMoonDiagnosticWire.encode(
                request.copy(action = HostedMoonAction.Both, durationMs = ms),
                cancel = false,
            )
            org.junit.Assert.assertTrue("expected durationMs=$ms in $speedJson", speedJson.contains(""""durationMs":$ms"""))
        }
    }
}
