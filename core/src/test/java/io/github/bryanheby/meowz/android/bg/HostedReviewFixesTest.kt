package io.github.bryanheby.meowz.android.bg

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.rusttier.android.perapp.AtomicPerAppStore
import org.rusttier.android.perapp.PerAppMode
import org.rusttier.android.perapp.PerAppPolicy
import org.rusttier.android.perapp.PerAppPolicyException

class HostedReviewFixesTest {
    @Test
    fun corruptPerAppFileFailsNewTransitionInsteadOfWideningToAll() {
        val dir = Files.createTempDirectory("hosted-corrupt-perapp").toFile()
        try {
            val file = dir.resolve("per_app_routing.json")
            file.writeText("""{"mode":"allow","packages":["com.broken""", Charsets.UTF_8)
            val store = AtomicPerAppStore(file)

            val thrown = runCatching {
                HostedAppPolicy.forTransition(
                    savedProxy = VpnAppCapture("allow", setOf("com.proxy")),
                    enableProxy = false,
                    enableRustTier = true,
                    retainedProxy = null,
                    retainedRustTier = null,
                ) {
                    try {
                        store.load()
                    } catch (_: PerAppPolicyException) {
                        throw IllegalStateException("rusttier_app_rules_invalid")
                    }
                }
            }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException)
            assertEquals("rusttier_app_rules_invalid", thrown?.message)

            // Unknown mode must also reject instead of widening to All.
            file.writeText("""{"mode":"everything","packages":["com.only.one"]}""", Charsets.UTF_8)
            val unknownMode = runCatching { store.load() }.exceptionOrNull()
            assertTrue(unknownMode is PerAppPolicyException)

            // When an RT policy is already installed, transition retains it without touching the corrupt file.
            val installed = HostedAppPolicy(
                configuredProxy = VpnAppCapture.None,
                configuredRustTier = PerAppPolicy(PerAppMode.Allow, setOf("com.allowed")),
                proxyEnabled = false,
                rustTierEnabled = true,
            )
            val kept = HostedAppPolicy.forTransition(
                savedProxy = VpnAppCapture.None,
                enableProxy = false,
                enableRustTier = true,
                retainedProxy = null,
                retainedRustTier = installed,
            ) { store.load() }
            assertEquals(VpnAppCapture("allow", setOf("com.allowed")), kept.rustTier)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun moonPickerAndBinderAgreeOnTheNativePerDirectionLimit() {
        for (seconds in listOf(1, 2, 5, 10)) {
            val millis = hostedMoonDurationMs(seconds)
            assertEquals(seconds * 1_000, millis)
            assertEquals(millis, HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", millis)))
        }
        for (seconds in listOf(Int.MIN_VALUE, 0, 11, 15, Int.MAX_VALUE)) {
            assertNull(hostedMoonDurationMs(seconds))
        }
        for (millis in listOf(10_001, 15_000, Long.MAX_VALUE)) {
            assertNull(HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", millis)))
        }
    }

    @Test
    fun parseMoonDurationMsAcceptsConfiguredDurationsAndRejectsInvalidValues() {
        assertEquals(1_000, HostedPeerMoonManagement.parseMoonDurationMs(JSONObject()))
        assertEquals(2_000, HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", 2_000)))
        assertEquals(5_000, HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", 5_000)))
        assertEquals(10_000, HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", 10_000)))
        assertNull(HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", 500)))
        assertNull(HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", 20_000)))
        assertNull(HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", 2_500.5)))
        assertNull(HostedPeerMoonManagement.parseMoonDurationMs(JSONObject().put("durationMs", "5000")))
    }
}
