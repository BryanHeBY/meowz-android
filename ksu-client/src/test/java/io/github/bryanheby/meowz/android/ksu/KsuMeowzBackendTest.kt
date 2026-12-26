package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.contract.KsuConnectionStatus
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import io.github.bryanheby.meowz.android.preference.ThemeMode
import io.github.bryanheby.meowz.android.repo.PerAppConfig
import io.github.bryanheby.meowz.android.repo.PerAppMode
import io.github.bryanheby.meowz.android.vpn.ServiceState
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
    fun `missing ping socket retires the live run and closes its traffic WebSocket`() = runBlocking {
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val client = okHttp.newBuilder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/ksu/ping") throw IOException("connect failed: ENOENT")
            chain.proceed(chain.request())
        }.build()
        val (srv, inst) = newFastBackend(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/ksu/status" -> MockResponse().setBody(
                    """{"pid":123,"runtime":{"state":"connected","runId":"live","profileName":"A","actualMode":"tproxy"},"traffic":{"rxRate":22}}""",
                )
                "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                "/traffic" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        opened.countDown()
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                        closed.countDown()
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }, clientBuilder = { client })
        try {
            inst.bind(dummyContext())
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            assertEquals("live", inst.lifecycle.value.runId)
            assertEquals(22L, inst.traffic.value.rxRate)
            assertTrue(inst.testConnection().isFailure)
            assertEquals(KsuConnectionStatus.SocketMissing("/dev/meowz/fast.sock"), inst.snapshot.value.connectionStatus)
            assertEquals(ServiceState.Idle, inst.lifecycle.value.state)
            assertEquals(ServiceState.Idle, inst.state.value)
            assertNull(inst.lifecycle.value.runId)
            assertNull(inst.snapshot.value.actualMode)
            assertNull(inst.snapshot.value.pid)
            assertEquals("", inst.profileName.value)
            assertEquals(0L, inst.traffic.value.rxRate)
            assertTrue(closed.await(5, TimeUnit.SECONDS))
        } finally {
            inst.unbind(dummyContext())
            srv.shutdown()
        }
    }

    @Test
    fun `cancelled settings check restores the last receipt even when an older status returns late`() = runBlocking {
        val ping = """{"ok":true,"pid":22,"daemonVersion":"1"}"""
        server.enqueue(MockResponse().setBody(ping))
        server.enqueue(MockResponse().setBody("""{"pid":22,"runtime":{"state":"stopped"}}"""))
        val stable = backend.testConnection().getOrThrow()
        val firstStatus = CountDownLatch(1)
        val nextPing = CountDownLatch(1)
        val releaseStatus = CountDownLatch(1)
        val releasePing = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/ksu/status") {
                    firstStatus.countDown()
                    releaseStatus.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"pid":33,"runtime":{"state":"connected","runId":"stale"}}""")
                }
                if (firstStatus.count == 0L) {
                    nextPing.countDown()
                    releasePing.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setBody(ping)
            }
        }
        try {
            val first = async(Dispatchers.IO) { backend.testConnection() }
            assertTrue(firstStatus.await(5, TimeUnit.SECONDS))
            val next = async(Dispatchers.IO) { backend.testConnection() }
            assertTrue(nextPing.await(5, TimeUnit.SECONDS))
            releaseStatus.countDown()
            assertTrue(first.await().isFailure)
            assertEquals(KsuConnectionStatus.Connecting, backend.snapshot.value.connectionStatus)
            next.cancelAndJoin()
            assertEquals(stable, backend.snapshot.value)
            assertEquals(ServiceState.Stopped, backend.state.value)
        } finally {
            releaseStatus.countDown()
            releasePing.countDown()
        }
    }

    @Test
    fun `old connected poll cannot mask a newer failed settings ping`() =
        checkPollDuringPing(oldPollSucceeded = true)

    @Test
    fun `old failed poll cannot mask a newer successful settings ping`() =
        checkPollDuringPing(oldPollSucceeded = false)

    @Test
    fun `cancelling a check cannot give the earlier poll ownership again`() =
        checkPollDuringPing(oldPollSucceeded = true, cancelFirst = true)

    private fun checkPollDuringPing(oldPollSucceeded: Boolean, cancelFirst: Boolean = false) = runBlocking {
        val stable = backend.snapshot.value
        val polling = CountDownLatch(1)
        val checking = CountDownLatch(1)
        val profiles = CountDownLatch(1)
        val releaseStatus = CountDownLatch(1)
        val releasePing = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/ksu/status" -> {
                    if (polling.count == 0L) {
                        MockResponse().setBody("""{"pid":33,"runtime":{"state":"stopped"}}""")
                    } else {
                        polling.countDown()
                        releaseStatus.await(5, TimeUnit.SECONDS)
                        if (oldPollSucceeded) {
                            MockResponse().setBody("""{"pid":22,"runtime":{"state":"connected","runId":"retired"}}""")
                        } else {
                            MockResponse().setResponseCode(500)
                        }
                    }
                }
                "/ksu/profiles" -> {
                    profiles.countDown()
                    MockResponse().setBody("""{"profiles":[]}""")
                }
                "/ksu/ping" -> {
                    checking.countDown()
                    releasePing.await(5, TimeUnit.SECONDS)
                    if (oldPollSucceeded) MockResponse().setResponseCode(500)
                    else MockResponse().setBody("""{"ok":true,"pid":33,"daemonVersion":"1"}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            backend.refresh()
            assertTrue(polling.await(5, TimeUnit.SECONDS))
            val check = async(Dispatchers.IO) { backend.testConnection() }
            assertTrue(checking.await(5, TimeUnit.SECONDS))
            if (cancelFirst) check.cancelAndJoin()
            releaseStatus.countDown()
            // /profiles starts only after refresh() has consumed the old /status response.
            assertTrue(profiles.await(5, TimeUnit.SECONDS))
            if (cancelFirst) {
                assertEquals(stable, backend.snapshot.value)
                assertNull(backend.lifecycle.value.runId)
                return@runBlocking
            }
            assertEquals(KsuConnectionStatus.Connecting, backend.snapshot.value.connectionStatus)
            assertNull(backend.lifecycle.value.runId)
            releasePing.countDown()
            if (oldPollSucceeded) {
                assertTrue(check.await().isFailure)
                assertTrue(backend.snapshot.value.connectionStatus is KsuConnectionStatus.DaemonError)
                assertEquals(ServiceState.Idle, backend.state.value)
            } else {
                assertEquals(33, check.await().getOrThrow().pid)
                assertEquals(KsuConnectionStatus.Connected, backend.snapshot.value.connectionStatus)
                assertEquals(ServiceState.Stopped, backend.state.value)
            }
        } finally {
            releaseStatus.countDown()
            releasePing.countDown()
        }
    }

    @Test
    fun `status poll started before a failed connection test cannot resurrect a retired run`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val profiles = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/ksu/status" -> {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"runtime":{"state":"connected","runId":"retired"}}""")
                }
                "/ksu/profiles" -> {
                    profiles.countDown() // refresh() requests profiles only after applying the status.
                    MockResponse().setBody("""{"profiles":[]}""")
                }
                else -> MockResponse().setResponseCode(500)
            }
        }
        try {
            backend.refresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(backend.testConnection().isFailure)
            release.countDown()
            assertTrue(profiles.await(5, TimeUnit.SECONDS))
            assertTrue(backend.snapshot.value.connectionStatus is KsuConnectionStatus.DaemonError)
            assertEquals(ServiceState.Idle, backend.state.value)
            assertNull(backend.lifecycle.value.runId)
        } finally {
            release.countDown()
        }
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
    fun `saved DNS is not an applied receipt for a live generation`() = runBlocking {
        val client = KsuDaemonClient(baseUrl = server.url("/"), clientProvider = { okHttp })
        server.enqueue(MockResponse().setBody("""{"outcome":"saved"}"""))
        assertEquals("PROFILE_CHANGED", client.applyDns("{}", 1, "live"))
        assertTrue(server.takeRequest().body.readUtf8().contains(""""expectedRunId":"live""""))
        server.enqueue(MockResponse().setBody("""{"outcome":"saved"}"""))
        assertNull(client.applyDns("{}", 1, ""))
        server.enqueue(MockResponse().setBody("""{"outcome":"rejected"}"""))
        assertEquals("SAVE_FAILED", client.applyDns("{}", 1, ""))
        server.enqueue(MockResponse().setBody("""{"outcome":"applied"}"""))
        assertNull(client.applyDns("{}", 1, "live"))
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

    private fun newFastBackend(
        dispatcher: Dispatcher,
        clientBuilder: () -> OkHttpClient = { okHttp },
        testScope: CoroutineScope = scope,
    ): Pair<MockWebServer, KsuMeowzBackend> {
        val srv = MockWebServer()
        srv.dispatcher = dispatcher
        srv.start()
        val inst = KsuMeowzBackend(
            scope = testScope,
            initialSocketPath = "/dev/meowz/fast.sock",
            readTheme = { ThemeMode.SYSTEM },
            writeTheme = {},
            readExitIp = { false },
            writeExitIp = {},
            saveSocketPath = {},
            clearSocketPath = {},
            baseUrl = srv.url("/"),
            clientFactory = { clientBuilder() },
            transitionPollIntervalMs = 25L,
            initialPollDelayMs = 10L,
        )
        return srv to inst
    }

    private suspend fun awaitState(inst: KsuMeowzBackend, target: ServiceState, timeoutMs: Long = 3_000L) {
        withTimeout(timeoutMs) {
            inst.state.first { it == target }
        }
    }

    @Test
    fun `connect polls Connecting state during startRuntime and turns Connected immediately on completion`() = runBlocking {
        val releaseStart = CountDownLatch(1)
        val startEntered = CountDownLatch(1)
        val statusPolls = AtomicInteger(0)
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/runtime/start" -> {
                        startEntered.countDown()
                        releaseStart.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"connected","runId":"run-1","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                        )
                    }
                    "/ksu/status" -> {
                        statusPolls.incrementAndGet()
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"connecting","runId":"run-1","desiredMode":"tproxy"}}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        try {
            val connectJob = async(Dispatchers.IO) { inst.connect(dummyContext()) }
            assertTrue(startEntered.await(5, TimeUnit.SECONDS))
            awaitState(inst, ServiceState.Connecting)
            assertTrue(statusPolls.get() >= 1)
            releaseStart.countDown()
            assertNull(connectJob.await())
            assertEquals(ServiceState.Connected, inst.state.value)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `connect continues independently when caller coroutine is cancelled mid-start`() = runBlocking {
        val releaseStart = CountDownLatch(1)
        val startEntered = CountDownLatch(1)
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/runtime/start" -> {
                        startEntered.countDown()
                        releaseStart.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"connected","runId":"run-detached","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                        )
                    }
                    "/ksu/status" -> MockResponse().setBody(
                        """{"revision":1,"runtime":{"state":"connecting","runId":"run-detached","desiredMode":"tproxy"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        try {
            val callerJob = launch(Dispatchers.IO) { inst.connect(dummyContext()) }
            assertTrue(startEntered.await(5, TimeUnit.SECONDS))
            awaitState(inst, ServiceState.Connecting)
            callerJob.cancel()
            callerJob.join()
            releaseStart.countDown()
            awaitState(inst, ServiceState.Connected)
            assertEquals("run-detached", inst.lifecycle.value.runId)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `connect timeout keeps polling actual daemon status without fabricating disconnected or connected`() = runBlocking {
        val statusPolls = AtomicInteger(0)
        val observedStates = java.util.Collections.synchronizedList(mutableListOf<ServiceState>())
        val timeoutClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/ksu/runtime/start") {
                    throw java.net.SocketTimeoutException("simulated start timeout")
                }
                chain.proceed(chain.request())
            }
            .build()
        val (srv, inst) = newFastBackend(
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/status" -> {
                        val n = statusPolls.incrementAndGet()
                        val st = if (n <= 2) "connecting" else "connected"
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"$st","runId":"run-slow","desiredMode":"tproxy"}}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            },
            clientBuilder = { timeoutClient },
        )
        val collector = launch(Dispatchers.Unconfined) {
            inst.state.collect { observedStates.add(it) }
        }
        try {
            val err = inst.connect(dummyContext())
            assertNull(err)
            awaitState(inst, ServiceState.Connected)
            assertTrue("expected Connecting observed before Connected: $observedStates", ServiceState.Connecting in observedStates)
            assertTrue("must not fabricate Stopped during timeout: $observedStates", ServiceState.Stopped !in observedStates)
        } finally {
            collector.cancel()
            srv.shutdown()
            timeoutClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun `connect failure rolls back to Stopped and surfaces daemon lastError`() = runBlocking {
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/runtime/start" -> MockResponse().setResponseCode(500).setBody(
                        """{"error":"start_failed","message":"port 7890 busy"}""",
                    )
                    "/ksu/status" -> MockResponse().setBody(
                        """{"revision":1,"runtime":{"state":"stopped","lastError":"port 7890 busy","lastErrorCode":"start_failed"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        try {
            val err = inst.connect(dummyContext())
            assertEquals("port 7890 busy", err)
            assertEquals(ServiceState.Stopped, inst.state.value)
            assertEquals("port 7890 busy", inst.serviceIssue.value)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `unrelated status error cannot explain a rejected start`() = runBlocking {
        val (srv, inst) = newFastBackend(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/ksu/runtime/start" -> MockResponse().setResponseCode(500)
                    .setBody("""{"error":"start_failed","message":"sensitive-body"}""")
                "/ksu/status" -> MockResponse().setBody(
                    """{"runtime":{"state":"stopped","lastError":"previous failure","lastErrorCode":"worker_exited"}}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        })
        try {
            assertEquals("HTTP 500 (start_failed)", inst.connect(dummyContext()))
            assertEquals(ServiceState.Stopped, inst.state.value)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `stale status poll does not overwrite newer authoritative Connected response`() = runBlocking {
        val pollEntered = CountDownLatch(1)
        val releasePoll = CountDownLatch(1)
        val statusCount = AtomicInteger(0)
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/status" -> {
                        val n = statusCount.incrementAndGet()
                        if (n == 1) {
                            pollEntered.countDown()
                            releasePoll.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"connecting","runId":"run-auth"}}""",
                        )
                    }
                    "/ksu/runtime/start" -> MockResponse().setBody(
                        """{"revision":1,"runtime":{"state":"connected","runId":"run-auth","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                    )
                    "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        try {
            // Start a slow poll returning "connecting".
            inst.refresh()
            assertTrue(pollEntered.await(5, TimeUnit.SECONDS))
            // Authoritative start response arrives with "connected".
            assertNull(inst.connect(dummyContext()))
            assertEquals(ServiceState.Connected, inst.state.value)
            // Release stale "connecting" poll; state must remain Connected.
            releasePoll.countDown()
            kotlinx.coroutines.delay(100)
            assertEquals(ServiceState.Connected, inst.state.value)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `stale failed status poll does not overwrite newer authoritative Connected response`() = runBlocking {
        val pollEntered = CountDownLatch(1)
        val releasePoll = CountDownLatch(1)
        val statusCount = AtomicInteger(0)
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.path) {
                    "/ksu/status" -> {
                        val n = statusCount.incrementAndGet()
                        if (n == 1) {
                            pollEntered.countDown()
                            releasePoll.await(5, TimeUnit.SECONDS)
                            return MockResponse().setResponseCode(500)
                        }
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"connecting","runId":"run-auth"}}""",
                        )
                    }
                    "/ksu/runtime/start" -> MockResponse().setBody(
                        """{"revision":1,"runtime":{"state":"connected","runId":"run-auth","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                    )
                    "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                    else -> MockResponse().setResponseCode(404)
                    }
                }
            },
        )
        try {
            // Start a poll which will fail after a newer start.
            inst.refresh()
            assertTrue(pollEntered.await(5, TimeUnit.SECONDS))
            // Authoritative start response arrives with "connected".
            assertNull(inst.connect(dummyContext()))
            assertEquals(ServiceState.Connected, inst.state.value)
            // Release stale failure; state must remain Connected.
            releasePoll.countDown()
            kotlinx.coroutines.delay(100)
            assertEquals(ServiceState.Connected, inst.state.value)
        } finally {
            srv.shutdown()
        }
    }


    @Test
    fun `a persisted per-app write can retry after apply failure without claiming success`() = runBlocking {
        val desired = PerAppConfig(PerAppMode.Proxy, setOf("com.a"))
        server.enqueue(MockResponse().setBody("""{"revision":1}"""))
        backend.perApp.load()
        val durable = """{"perApp":{"mode":"proxy","packages":["com.a"]}}"""
        server.enqueue(MockResponse().setBody("""{"revision":2,"settings":$durable,"applyError":"rejected"}"""))
        assertTrue(runCatching { backend.perApp.save(desired) }.isFailure)
        server.enqueue(MockResponse().setBody("""{"revision":3,"settings":$durable}"""))
        backend.perApp.save(desired)
        assertEquals("GET", server.takeRequest().method)
        assertEquals("PATCH", server.takeRequest().method)
        assertTrue(server.takeRequest().body.readUtf8().contains(""""expectedRevision":2"""))
    }

    @Test
    fun `daemon errors never expose profile bytes or nested subscription errors`() = runBlocking {
        val client = KsuDaemonClient(baseUrl = server.url("/"), clientProvider = { okHttp })
        val secret = "https://example.invalid/?key=sensitive-marker"
        for (reply in listOf(
            MockResponse().setResponseCode(502).setBody(secret),
            MockResponse().setResponseCode(400).setBody("""{"error":"invalid_request","message":"$secret"}"""),
            MockResponse().setBody("""{"pid":"$secret"}"""),
        )) {
            server.enqueue(reply)
            val failure = requireNotNull(runCatching { client.status() }.exceptionOrNull())
            assertTrue(!failure.stackTraceToString().contains("sensitive-marker"))
        }
    }

    @Test
    fun `late connection failure cannot replace an authoritative start`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val (srv, inst) = newFastBackend(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/ksu/ping" -> {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(500)
                }
                "/ksu/runtime/start", "/ksu/status" -> MockResponse().setBody(
                    """{"revision":1,"runtime":{"state":"connected","runId":"new","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                )
                "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                else -> MockResponse().setResponseCode(404)
            }
        })
        try {
            val old = async(Dispatchers.IO) { inst.testConnection() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNull(inst.connect(dummyContext()))
            val connected = inst.snapshot.value.connectionStatus
            release.countDown()
            assertTrue(old.await().isFailure)
            assertEquals(ServiceState.Connected, inst.state.value)
            assertEquals(connected, inst.snapshot.value.connectionStatus)
        } finally {
            release.countDown()
            srv.shutdown()
        }
    }

    @Test
    fun `a future protocol cannot be reported as compatible`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"pid":11,"daemonVersion":"1","protocolVersion":99}"""))
        assertTrue(backend.testConnection().isFailure)
        assertTrue(backend.connect(dummyContext()) != null)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `usage periods share one read and failures never masquerade as zero`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"today":{"tx":7,"rx":0},"thisMonth":{"tx":107,"rx":0}}"""))
        val totals = backend.trafficHistory.periods()
        assertEquals(7L, totals.today.tx)
        assertEquals(107L, totals.thisMonth.tx)
        assertEquals(1, server.requestCount)
        for (bad in listOf("{}", """{"today":{"tx":7},"thisMonth":{"tx":107,"rx":0}}""")) {
            server.enqueue(MockResponse().setBody(bad))
            assertTrue(runCatching { backend.trafficHistory.periods() }.isFailure)
        }
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(runCatching { backend.trafficHistory.periods() }.isFailure)
    }

    @Test
    fun `opposite intents between two starts must preserve the final start`() = runBlocking {
        val first = CountDownLatch(1)
        val release = CountDownLatch(1)
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        val (srv, instance) = newFastBackend(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/ksu/runtime/") == true) {
                    commands.add(request.path!!.substringAfterLast('/'))
                    if (commands.size == 1) {
                        first.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                }
                return MockResponse().setBody("""{"revision":1,"runtime":{"state":"stopped"}}""")
            }
        })
        try {
            val order = kotlinx.coroutines.CoroutineStart.UNDISPATCHED
            val a = async(start = order) { instance.connect(dummyContext()) }
            assertTrue(first.await(5, TimeUnit.SECONDS))
            val b = async(start = order) { instance.disconnect(dummyContext()) }
            assertEquals(false, instance.pendingStart.value)
            val c = async(start = order) { instance.connect(dummyContext()) }
            assertEquals(true, instance.pendingStart.value)
            release.countDown()
            a.await()
            b.await()
            c.await()
            assertEquals(listOf("start", "stop", "start"), commands.toList())
        } finally {
            release.countDown()
            srv.shutdown()
        }
    }

    @Test
    fun `refresh encountering Connecting automatically polls until Connected`() = runBlocking {
        val polls = AtomicInteger(0)
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/status" -> {
                        val n = polls.incrementAndGet()
                        val st = if (n == 1) "connecting" else "connected"
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"$st","runId":"run-resume","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                        )
                    }
                    "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        try {
            inst.refresh()
            awaitState(inst, ServiceState.Connected)
            assertTrue(polls.get() >= 2)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `traffic websocket disconnect reconciles reload runId change and emits reloads`() = runBlocking {
        val statusCount = AtomicInteger(0)
        val (srv, inst) = newFastBackend(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/status" -> {
                        val n = statusCount.incrementAndGet()
                        val runId = if (n == 1) "run-1" else "run-2"
                        MockResponse().setBody(
                            """{"revision":1,"runtime":{"state":"connected","runId":"$runId","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                        )
                    }
                    "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                    "/traffic" -> MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.close(1000, "reloaded")
                            }
                        },
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        val reloadReceived = async(Dispatchers.Unconfined) {
            inst.reloadEvents.reloads.first()
        }
        try {
            inst.bind(dummyContext())
            withTimeout(3_000L) {
                inst.lifecycle.first { it.runId == "run-2" }
                reloadReceived.await()
            }
        } finally {
            inst.unbind(dummyContext())
            reloadReceived.cancel()
            srv.shutdown()
        }
    }

    @Test
    fun `connect double timeout keeps reconciling until daemon responds Connected`() = runBlocking {
        val statusPolls = AtomicInteger(0)
        val observedStates = java.util.Collections.synchronizedList(mutableListOf<ServiceState>())
        val timeoutClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                if (path == "/ksu/runtime/start") {
                    throw java.net.SocketTimeoutException("simulated start timeout")
                }
                if (path == "/ksu/status") {
                    val n = statusPolls.incrementAndGet()
                    if (n in 2..3) {
                        throw java.net.SocketTimeoutException("simulated status timeout #$n")
                    }
                }
                chain.proceed(chain.request())
            }
            .build()
        val (srv, inst) = newFastBackend(
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/ksu/status" -> {
                        if (statusPolls.get() <= 1) {
                            MockResponse().setBody(
                                """{"revision":1,"runtime":{"state":"stopped"}}""",
                            )
                        } else {
                            MockResponse().setBody(
                                """{"revision":1,"runtime":{"state":"connected","runId":"run-double-to","desiredMode":"tproxy","actualMode":"tproxy"}}""",
                            )
                        }
                    }
                    "/ksu/profiles" -> MockResponse().setBody("""{"profiles":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            },
            clientBuilder = { timeoutClient },
        )
        try {
            // Prime state to Stopped before starting the double-timeout transition.
            inst.refresh()
            awaitState(inst, ServiceState.Stopped)
            val collector = launch(Dispatchers.Unconfined) {
                inst.state.collect { observedStates.add(it) }
            }
            try {
                val err = inst.connect(dummyContext())
                assertTrue("expected timeout error from connect(): $err", err != null)
                awaitState(inst, ServiceState.Connected, timeoutMs = 5_000L)
                assertTrue("must not fabricate Idle during double timeout: $observedStates", ServiceState.Idle !in observedStates)
            } finally {
                collector.cancel()
            }
        } finally {
            srv.shutdown()
            timeoutClient.dispatcher.executorService.shutdownNow()
        }
    }

    private fun dummyContext(): android.content.Context {
        // KsuMeowzBackend never calls methods on the passed Context; allocate a
        // bare stub instance without running the Android SDK stub constructor.
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
    }
}
