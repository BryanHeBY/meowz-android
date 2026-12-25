package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import java.io.IOException
import java.net.Proxy
import java.net.UnknownServiceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `classifyKsuFailure maps auth, cleartext, daemon error, missing socket, permission denied, and generic IO errors`() {
        val socket = "/dev/meowz/meowz.sock"

        val auth = classifyKsuFailure(IOException("wrap", KsuPeerAuthException(1000)), socket)
        assertTrue(auth is KsuConnectionStatus.PeerAuthFailed)

        val cleartext = classifyKsuFailure(
            UnknownServiceException("CLEARTEXT communication to meowz.local not permitted by network security policy"),
            socket,
        )
        assertTrue(cleartext is KsuConnectionStatus.CleartextBlocked)

        val cleartextWrapped = classifyKsuFailure(
            IOException("request failed", UnknownServiceException("not permitted")),
            socket,
        )
        assertTrue(cleartextWrapped is KsuConnectionStatus.CleartextBlocked)

        val daemonErr = classifyKsuFailure(KsuHttpException(500, "internal", null, "boom"), socket)
        assertEquals(KsuConnectionStatus.DaemonError("boom"), daemonErr)

        val missing = classifyKsuFailure(IOException("connect failed: ENOENT (No such file or directory)"), socket)
        assertEquals(KsuConnectionStatus.SocketMissing(socket), missing)

        val denied = classifyKsuFailure(IOException("EACCES: Permission denied"), socket)
        assertEquals(KsuConnectionStatus.PermissionDenied(socket), denied)

        val generic = classifyKsuFailure(IOException("connection reset by peer"), socket)
        assertEquals(KsuConnectionStatus.Unavailable("connection reset by peer"), generic)
    }

    @Test
    fun `unix host constant stays consistent and okHttp client disables proxy and redirects`() {
        assertEquals("meowz.local", MeowzAndroidApi.UNIX_HOST)
        assertEquals(MeowzAndroidApi.UNIX_HOST, KsuDaemonClient.DEFAULT_BASE_URL.host)
        val client = createKsuOkHttpClient("/dev/meowz/meowz.sock")
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertTrue(client.dns === UnixLocalDns)
        assertTrue(client.socketFactory is PeerVerifiedLocalSocketFactory)
        assertFalse(client.followRedirects)
        assertFalse(client.retryOnConnectionFailure)
    }
}
