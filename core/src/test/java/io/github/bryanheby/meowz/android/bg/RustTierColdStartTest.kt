package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.RustTierPrivateConsentStore
import io.github.bryanheby.meowz.android.preference.RustTierPrivateConsentStore.Saved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RustTierColdStartTest {
    @get:Rule val folder = TemporaryFolder()
    private val network = "1234567890abcdef"
    private val digest = RustTierPrivateConsentStore.selectionDigest("selected test policy")
    private val storeFile get() = File(folder.root, "consent")
    private val store get() = RustTierPrivateConsentStore(storeFile)
    private val path get() = RustTierColdStart.Gate(42, digest, "test-engine", 7, true)

    @Test
    fun regularBuildKeepsOnlyUnrequestedLegacyDefault() {
        assertNull(RustTierColdStart.prepare(store.load(), null, false))
        store.approve(42, digest, network, listOf("10.244.0.0/16"))
        assertThrows(IllegalStateException::class.java) { RustTierColdStart.prepare(store.load(), path, false) }
        store.revoke()
        assertThrows(IllegalStateException::class.java) { RustTierColdStart.prepare(store.load(), null, false) }
    }

    @Test
    fun consentMustMatchCurrentSelectionAndProtectedPhysicalRun() {
        val granted = store.approve(42, digest, network, listOf("10.244.0.0/16"))
        val prepare = checkNotNull(RustTierColdStart.prepare(store.load(), path, true))
        assertEquals(15L, prepare.wireEpoch)
        assertTrue(prepare.isCurrent(granted, path))
        for (wrong in listOf(
            path.copy(profileId = 43), path.copy(selectionDigest = "bad"), path.copy(runId = ""),
            path.copy(physicalEpoch = 0), path.copy(physicalEpoch = 1L shl 61), path.copy(nonVpnUnderlay = false),
        )) {
            assertThrows(IllegalStateException::class.java) { RustTierColdStart.prepare(store.load(), wrong, true) }
        }
        assertFalse(prepare.isCurrent(granted, path.copy(physicalEpoch = 8)))
        assertFalse(prepare.isCurrent(granted, path.copy(runId = "restarted")))
        val revoked = store.revoke()
        assertEquals(granted.generation + 1, revoked.generation)
        assertFalse(prepare.isCurrent(store.load(), path))
        val another = store.approve(42, digest, network, listOf("10.244.0.0/16"))
        assertFalse(prepare.isCurrent(another, path))
    }

    @Test
    fun consentCannotAuthorizePublicDefaultMalformedOrTunScopes() {
        for (scope in listOf("0.0.0.0/0", "8.8.8.8/32", "fd12::/64", "10.0.0.1/8", "10.1.2.3", "172.19.0.0/16", "010.1.2.0/24")) {
            assertThrows(IllegalArgumentException::class.java) { store.approve(42, digest, network, listOf(scope)) }
        }
        assertThrows(IllegalArgumentException::class.java) { store.approve(42, digest, network, emptyList()) }
        val grant = store.approve(42, digest, network, listOf("192.168.8.0/24", "10.244.1.0/24", "192.168.8.0/24"))
        assertEquals(listOf("10.244.1.0/24", "192.168.8.0/24"), grant.scopes)
        assertEquals(grant, store.load())
    }

    @Test
    fun malformedOrOversizeRecordNeverBecomesMissing() {
        for (record in listOf(byteArrayOf(0xc0.toByte()), ByteArray(4097), "v1\nrevoked\n1".encodeToByteArray())) {
            storeFile.writeBytes(record)
            assertEquals(Saved.Invalid, store.load())
            assertThrows(IllegalStateException::class.java) { RustTierColdStart.prepare(store.load(), null, false) }
        }
    }
}
