package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.preference.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KsuMeowzBackendTest {
    private lateinit var server: MockWebServer
    private lateinit var okHttp: OkHttpClient
    private lateinit var scope: CoroutineScope
    private lateinit var backend: KsuMeowzBackend

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        okHttp = OkHttpClient()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        backend = KsuMeowzBackend(
            scope = scope,
            initialSocketPath = "/dev/meowz/meowz.sock",
            readTheme = { ThemeMode.SYSTEM },
            writeTheme = {},
            readExitIp = { false },
            writeExitIp = {},
            saveSocketPath = {},
            clearSocketPath = {},
            baseUrl = server.url("/"),
            clientFactory = { okHttp },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
        okHttp.dispatcher.executorService.shutdownNow()
    }

    @Test
    fun `setProxyMode retries once after 409 revision_conflict and exposes desired vs actual readback`() = runBlocking {
        // 1. Initial GET /ksu/status -> revision 1
        server.enqueue(
            MockResponse().setBody(
                """{"revision":1,"allowAppManage":true,"runtime":{"state":"connected","desiredMode":"tproxy","actualMode":"tproxy"}}""",
            ),
        )
        // 2. First PATCH /ksu/settings with expectedRevision=1 -> 409 conflict
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":"revision_conflict","message":"stale"}""",
            ),
        )
        // 3. Refresh GET /ksu/status -> revision 5
        server.enqueue(
            MockResponse().setBody(
                """{"revision":5,"allowAppManage":true,"runtime":{"state":"connected","desiredMode":"tproxy","actualMode":"tproxy"}}""",
            ),
        )
        // 4. Retry PATCH /ksu/settings with expectedRevision=5 -> success, desired=tun while actual=tproxy
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "revision":6,
                  "allowAppManage":true,
                  "runtime":{
                    "state":"connected",
                    "desiredMode":"tun",
                    "actualMode":"tproxy",
                    "actualFirewallV4":"iptables"
                  }
                }
                """.trimIndent(),
            ),
        )

        val result = backend.setProxyMode(KsuProxyMode.TUN)
        assertTrue(result.isSuccess)
        val snap = result.getOrThrow()
        assertEquals(KsuConnectionStatus.Connected, snap.connectionStatus)
        assertEquals(6L, snap.revision)
        assertEquals(KsuProxyMode.TUN, snap.desiredMode)
        assertEquals(KsuProxyMode.TPROXY, snap.actualMode)
        assertEquals("iptables", snap.actualFirewallV4)

        assertEquals("/ksu/status", server.takeRequest().path)
        val firstPatch = server.takeRequest()
        assertEquals("PATCH", firstPatch.method)
        assertTrue(firstPatch.body.readUtf8().contains(""""expectedRevision":1"""))
        assertEquals("/ksu/status", server.takeRequest().path)
        val secondPatch = server.takeRequest()
        assertEquals("PATCH", secondPatch.method)
        assertTrue(secondPatch.body.readUtf8().contains(""""expectedRevision":5"""))
    }
}
