package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerAuthAndErrorClassificationTest {

    @Test
    fun `verifyDaemonPeerUid allows only root uid 0`() {
        verifyDaemonPeerUid(0)

        for (badUid in listOf(-1, 1000, 10234, 2000)) {
            val err = runCatching { verifyDaemonPeerUid(badUid) }.exceptionOrNull()
            assertTrue("Expected KsuPeerAuthException for uid=$badUid", err is KsuPeerAuthException)
            assertEquals(badUid, (err as KsuPeerAuthException).actualUid)
        }
    }

    @Test
    fun `classifyKsuFailure maps auth, missing socket, permission denied, and generic IO errors`() {
        val socket = "/dev/meowz/meowz.sock"

        val auth = classifyKsuFailure(IOException("wrap", KsuPeerAuthException(1000)), socket)
        assertTrue(auth is KsuConnectionStatus.PeerAuthFailed)

        val missing = classifyKsuFailure(IOException("connect failed: ENOENT (No such file or directory)"), socket)
        assertEquals(KsuConnectionStatus.SocketMissing(socket), missing)

        val denied = classifyKsuFailure(IOException("EACCES: Permission denied"), socket)
        assertEquals(KsuConnectionStatus.PermissionDenied(socket), denied)

        val generic = classifyKsuFailure(IOException("connection reset by peer"), socket)
        assertEquals(KsuConnectionStatus.Unavailable("connection reset by peer"), generic)
    }
}
