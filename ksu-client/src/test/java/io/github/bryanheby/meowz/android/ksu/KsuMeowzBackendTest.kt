package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.preference.ThemeMode
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppMode
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun `testConnection rejects ok false, missing fields, and status failure`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":false,"pid":10,"daemonVersion":"0.1.0"}"""))
        val okFalse = backend.testConnection()
        assertTrue(okFalse.isFailure)
        assertTrue(backend.snapshot.value.connectionStatus is KsuConnectionStatus.DaemonError)

        server.enqueue(MockResponse().setBody("""{"ok":true,"pid":10,"daemonVersion":"0.1.0"}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"internal","message":"boom"}"""))
        val statusFail = backend.testConnection()
        assertTrue(statusFail.isFailure)
        assertTrue(backend.snapshot.value.connectionStatus is KsuConnectionStatus.DaemonError)
    }

    @Test
    fun `perApp save rejects same-field 409 conflict without overwriting concurrent change`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"revision":2,"settings":{"perApp":{"mode":"proxy","packages":["com.a"]}}}""",
            ),
        )
        val loaded = backend.perApp.load()
        assertEquals(PerAppConfig(PerAppMode.Proxy, setOf("com.a")), loaded)

        // First PATCH hits 409
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"revision_conflict","message":"stale"}"""))
        // Reload reveals another client modified perApp concurrently
        server.enqueue(
            MockResponse().setBody(
                """{"revision":3,"settings":{"perApp":{"mode":"bypass","packages":["com.other"]}}}""",
            ),
        )

        val err = runCatching {
            backend.perApp.save(PerAppConfig(PerAppMode.Proxy, setOf("com.a", "com.b")))
        }.exceptionOrNull()
        assertTrue(err is KsuRevisionConflictException)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `socket switch discards slow stale response from previous socket`() = runBlocking {
        val gateA = CountDownLatch(1)
        val enteredA = CountDownLatch(1)
        val routerServer = MockWebServer()
        routerServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.getHeader("X-Sock") == "A") {
                    enteredA.countDown()
                    gateA.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody(
                        """{"revision":1,"pid":111,"runtime":{"state":"connected","profileName":"OldA"}}""",
                    )
                } else if (request.path == "/ksu/profiles") {
                    MockResponse().setBody("""{"profiles":[]}""")
                } else {
                    MockResponse().setBody(
                        """{"revision":9,"pid":222,"runtime":{"state":"stopped","profileName":"NewB"}}""",
                    )
                }
            }
        }
        routerServer.start()
        try {
            val dynamicBackend = KsuMeowzBackend(
                scope = scope,
                initialSocketPath = "/sock/A",
                readTheme = { ThemeMode.SYSTEM },
                writeTheme = {},
                readExitIp = { false },
                writeExitIp = {},
                saveSocketPath = {},
                clearSocketPath = {},
                baseUrl = routerServer.url("/"),
                clientFactory = { path ->
                    val tag = if (path.endsWith("/A")) "A" else "B"
                    OkHttpClient.Builder().addInterceptor { chain ->
                        chain.proceed(chain.request().newBuilder().header("X-Sock", tag).build())
                    }.build()
                },
            )
            val oldJob = async(Dispatchers.IO) { dynamicBackend.testConnection() }
            assertTrue(enteredA.await(5, TimeUnit.SECONDS))
            dynamicBackend.updateSocketPath("/sock/B")
            assertEquals(222, dynamicBackend.snapshot.value.pid)
            assertEquals("NewB", dynamicBackend.profileName.value)
            gateA.countDown()
            oldJob.await()
            assertEquals(222, dynamicBackend.snapshot.value.pid)
            assertEquals("/sock/B", dynamicBackend.snapshot.value.socketPath)
            assertEquals("NewB", dynamicBackend.profileName.value)
        } finally {
            routerServer.shutdown()
        }
    }

    @Test
    fun `patchSettings surfaces applyError while keeping readback state`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"revision":1,"runtime":{"state":"connected","desiredMode":"tproxy","actualMode":"tproxy"}}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"revision":2,"applyError":"port 7890 in use","runtime":{"state":"stopped","desiredMode":"system_proxy","lastError":"port 7890 in use"},"settings":{"mode":"system_proxy"}}""",
            ),
        )
        val result = backend.setProxyMode(KsuProxyMode.SYSTEM_PROXY)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals("port 7890 in use", result.exceptionOrNull()?.message)
        assertEquals(2L, backend.snapshot.value.revision)
        assertEquals(KsuProxyMode.SYSTEM_PROXY, backend.snapshot.value.desiredMode)
        assertNull(backend.snapshot.value.actualMode)
    }
}
