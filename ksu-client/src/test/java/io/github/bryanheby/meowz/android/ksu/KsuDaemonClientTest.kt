package io.github.bryanheby.meowz.android.ksu

import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.logbook.LogbookLevel
import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KsuDaemonClientTest {
    private lateinit var server: MockWebServer
    private lateinit var okHttp: OkHttpClient
    private lateinit var client: KsuDaemonClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        okHttp = OkHttpClient()
        client = KsuDaemonClient(
            baseUrl = server.url("/"),
            clientProvider = { okHttp },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        okHttp.dispatcher.executorService.shutdownNow()
    }

    @Test
    fun `ping and status decode protocol fields accurately`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"ok":true,"pid":4321,"daemonVersion":"0.1.0","engineVersion":"1.4.2","protocolVersion":1,"allowAppManage":true}""",
            ),
        )
        val ping = client.ping()
        assertTrue(ping.ok)
        assertEquals(4321, ping.pid)
        assertEquals("0.1.0", ping.daemonVersion)
        assertEquals("1.4.2", ping.engineVersion)
        assertEquals("/ksu/ping", server.takeRequest().path)

        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "daemonVersion":"0.1.0",
                  "engineVersion":"1.4.2",
                  "pid":4321,
                  "allowAppManage":false,
                  "revision":7,
                  "runtime":{
                    "state":"connected",
                    "runId":"run-1",
                    "profileId":2,
                    "profileName":"Main",
                    "desiredMode":"tproxy",
                    "actualMode":"tun",
                    "actualFirewallV4":"iptables",
                    "actualPorts":{"mixedPort":7890,"tproxyPort":7893}
                  },
                  "capabilities":{"tproxyV4":true,"tproxyV6":false,"firewallV4Backend":"iptables","tunSupported":true,"diagnostics":["nft missing"]},
                  "settings":{"mode":"tproxy","systemProxyAutoSet":false,"mixedPort":7890,"tproxyPort":7893,"startOnBoot":true},
                  "traffic":{"txRate":100,"rxRate":200,"txTotal":1000,"rxTotal":2000}
                }
                """.trimIndent(),
            ),
        )
        val status = client.status()
        assertEquals(7L, status.revision)
        assertEquals(false, status.allowAppManage)
        assertEquals("tun", status.runtime.actualMode)
        assertEquals("iptables", status.capabilities.firewallV4Backend)
        assertEquals(listOf("nft missing"), status.capabilities.diagnostics)
        assertEquals("/ksu/status", server.takeRequest().path)
    }

    @Test
    fun `runtime lifecycle endpoints and settings patch send expected verbs`() = runBlocking {
        val statusJson = """{"revision":2,"runtime":{"state":"connected","desiredMode":"tproxy","actualMode":"tproxy"}}"""
        server.enqueue(MockResponse().setBody(statusJson))
        server.enqueue(MockResponse().setBody(statusJson))
        server.enqueue(MockResponse().setBody(statusJson))
        server.enqueue(MockResponse().setBody(statusJson))

        client.startRuntime(profileId = 5)
        val startReq = server.takeRequest()
        assertEquals("POST", startReq.method)
        assertEquals("/ksu/runtime/start", startReq.path)
        assertTrue(startReq.body.readUtf8().contains("5"))

        client.stopRuntime()
        assertEquals("/ksu/runtime/stop", server.takeRequest().path)

        client.restartRuntime()
        assertEquals("/ksu/runtime/restart", server.takeRequest().path)

        client.patchSettings(KsuSettingsPatch(expectedRevision = 2, mode = "system_proxy"))
        val patchReq = server.takeRequest()
        assertEquals("PATCH", patchReq.method)
        assertEquals("/ksu/settings", patchReq.path)
        assertTrue(patchReq.body.readUtf8().contains("system_proxy"))
    }

    @Test
    fun `409 revision_conflict and 403 manage_disabled map to typed exceptions`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":"revision_conflict","message":"Revision mismatch","code":"rev_stale"}""",
            ),
        )
        val conflict = runCatching {
            client.patchSettings(KsuSettingsPatch(expectedRevision = 1, mode = "tun"))
        }.exceptionOrNull()
        assertTrue(conflict is KsuRevisionConflictException)
        assertEquals(409, (conflict as KsuRevisionConflictException).code)
        assertEquals("rev_stale", conflict.errorCode)

        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"error":"manage_disabled","message":"Read-only daemon","code":"ro"}""",
            ),
        )
        val forbidden = runCatching { client.stopRuntime() }.exceptionOrNull()
        assertTrue(forbidden is KsuManageDisabledException)
        assertEquals(403, (forbidden as KsuManageDisabledException).code)

        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":"port_in_use","message":"Port 7890 in use","code":"port_in_use"}""",
            ),
        )
        val portInUse = runCatching { client.startRuntime(profileId = 1) }.exceptionOrNull()
        assertTrue(portInUse is KsuHttpException)
        assertTrue(portInUse !is KsuRevisionConflictException)
        val httpErr = portInUse as KsuHttpException
        assertEquals(409, httpErr.code)
        assertEquals("port_in_use", httpErr.errorKind)
        assertEquals("port_in_use", httpErr.errorCode)
        assertEquals("Port 7890 in use", httpErr.message)
    }

    @Test
    fun `profile CRUD, logbook, ledger, and diagnostics hit expected endpoints`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"profiles":[{"id":1,"name":"Home","selected":true}]}"""))
        val list = client.listProfiles()
        assertEquals(1, list.size)
        assertEquals("Home", list.single().name)
        assertEquals("/ksu/profiles", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"id":2,"name":"Sub","url":"https://example.com"}"""))
        val added = client.addSubscription("Sub", "https://example.com")
        assertEquals(2L, added.id)
        assertEquals("/ksu/profiles/subscription", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        assertTrue(client.deleteProfile(2).ok)
        val delReq = server.takeRequest()
        assertEquals("DELETE", delReq.method)
        assertEquals("/ksu/profiles/2", delReq.path)

        server.enqueue(MockResponse().setBody("""{"entries":[],"hasMore":false}"""))
        client.readLogbook(before = 10, limit = 50, level = LogbookLevel.Warning, kind = "dns")
        val logReq = server.takeRequest()
        assertTrue(logReq.path!!.startsWith("/ksu/logbook?"))
        assertTrue(logReq.path!!.contains("level=warning"))
        assertTrue(logReq.path!!.contains("kind=dns"))

        server.enqueue(MockResponse().setBody("""{"rows":[]}"""))
        client.readTrafficLedger("2026-12-01", "2026-12-25", TrafficGroup.Host)
        val ledgerReq = server.takeRequest()
        assertTrue(ledgerReq.path!!.startsWith("/ksu/traffic/ledger?"))
        assertTrue(ledgerReq.path!!.contains("by=host"))
        assertTrue(ledgerReq.path!!.contains("sort=bytes"))
        val newest = TrafficOrder(TrafficSort.LastSeen)
        server.enqueue(MockResponse().setBody("""{"rows":[{"name":"old","upload":8}]}"""))
        val legacy = client.readTrafficLedger("2026-12-01", "2026-12-25", TrafficGroup.Host, order = newest)
        assertTrue(!legacy.supportsLastSeen && legacy.rows.single().lastSeen == null)
        assertTrue(server.takeRequest().path!!.contains("sort=lastSeen"))
        server.enqueue(MockResponse().setBody("""{"sort":"lastSeen","order":"desc","totalRows":1,"rows":[{"name":"a","lastSeen":1798331234567}]}"""))
        val current = client.readTrafficLedger("2026-12-01", "2026-12-25", TrafficGroup.Host, app = "org.example", order = newest)
        assertTrue(current.supportsLastSeen)
        assertEquals(1798331234567L, current.rows.single().lastSeen)
        assertEquals("org.example", server.takeRequest().requestUrl!!.queryParameter("app"))


        server.enqueue(MockResponse().setBody("""{"events":[{"time":123,"process":"DAEMON","kind":"TUN_EXIT","code":1,"pid":99}]}"""))
        val diag = client.readDiagnostics()
        assertEquals(1, diag.events.size)
        assertNotNull(diag.events.single().toModel())
        assertEquals("/ksu/diagnostics", server.takeRequest().path)
    }

    @Test
    fun `an old daemon ignoring page arguments returns the same filtered page as a current daemon`() = runBlocking {
        // The legacy endpoint returns the full byte ranking. The two highest
        // request counts sit *outside* its first two rows.
        server.enqueue(MockResponse().setBody(
            """
            {"upload":100,"requests":10,"rows":[
              {"name":"a","upload":40,"requests":1},{"name":"b","upload":30,"requests":2},
              {"name":"c","upload":20,"requests":3},{"name":"d","upload":10,"requests":4}
            ]}
            """.trimIndent(),
        ))
        server.enqueue(MockResponse().setBody(
            """
            {"upload":100,"requests":10,"sort":"requests","order":"desc","offset":2,"totalRows":4,
             "rows":[{"name":"b","upload":30,"requests":2},{"name":"a","upload":40,"requests":1}]}
            """.trimIndent(),
        ))
        for (current in listOf(false, true)) {
            val report = client.readTrafficLedger(
                "2026-11-30", "2026-12-01", TrafficGroup.Host,
                app = "org.example", policy = "A&B + 中文", network = "Wi-Fi",
                order = TrafficOrder(TrafficSort.Requests), limit = 2, offset = 2,
            )
            val url = server.takeRequest().requestUrl!!
            assertEquals("A&B + 中文", url.queryParameter("policy"))
            assertEquals("org.example", url.queryParameter("app"))
            assertEquals("Wi-Fi", url.queryParameter("interface"))
            assertEquals("requests", url.queryParameter("sort"))
            assertEquals("desc", url.queryParameter("order"))
            assertEquals("2", url.queryParameter("limit"))
            assertEquals("2", url.queryParameter("offset"))
            assertEquals(current, report.supportsLastSeen)
            assertEquals(listOf("b", "a"), report.rows.map { it.name })
            assertTrue(report.rows.all { it.lastSeen == null })
            assertEquals(4L, report.totalRows)
            assertEquals(2L, report.offset)
            assertEquals(100L, report.upload)
            assertEquals(10L, report.requests)
        }
    }

    @Test
    fun `stale windows and ledger errors cannot masquerade as legacy fallback`() = runBlocking {
        val replies = listOf(
            """{"sort":"bytes","order":"desc","totalRows":2,"offset":0,"rows":[{"name":"old"}]}""",
            """{"sort":"requests","order":"desc","totalRows":2,"offset":1,"rows":[{"name":"other"}]}""",
            """{"sort":"bytes","order":"desc","totalRows":2,"offset":1,"rows":[]}""",
            """{"rows":[],"error":"ledger busy"}""",
        )
        for ((index, reply) in replies.withIndex()) {
            server.enqueue(MockResponse().setBody(reply))
            val error = runCatching {
                client.readTrafficLedger("2026-12-01", "2026-12-01", TrafficGroup.App, limit = 1, offset = 1)
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(index + 1, server.requestCount)
        }
    }

    @Test
    fun `traffic websocket frames parse upload and download rates`() = runBlocking {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"up":12,"down":34,"upTotal":56,"downTotal":78}""")
                        webSocket.close(1000, "done")
                    }
                },
            ),
        )
        val stats = withTimeout(5_000) {
            client.observeTrafficWebSocket().first()
        }
        assertEquals(12L, stats.txRate)
        assertEquals(34L, stats.rxRate)
        assertEquals(56L, stats.txTotal)
        assertEquals(78L, stats.rxTotal)
    }

    @Test
    fun `MeowzAndroidApi works against root-mounted Clash endpoints`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"rules":[{"type":"Match","proxy":"DIRECT"}]}"""))
        val api = MeowzAndroidApi.create(baseClient = okHttp, baseUrl = server.url("/"))
        val rules = api.rules()
        assertEquals(1, rules.size)
        assertEquals("DIRECT", rules.single().proxy)
        assertEquals("/rules", server.takeRequest().path)
    }

    @Test
    fun `first write verifies protocol on this pool even when UI has not run`() = runBlocking {
        // Rewrite only inside the fixture, before connection/DNS. Use the production URL policy.
        fun socket() = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        var current = socket()
        val guarded = KsuDaemonClient(clientProvider = { current })
        server.enqueue(MockResponse().setBody("""{"ok":true,"pid":11,"daemonVersion":"1","protocolVersion":99}"""))
        assertTrue(runCatching { guarded.stopRuntime() }.isFailure)
        assertEquals("/ksu/ping", server.takeRequest().path)
        assertEquals(1, server.requestCount)
        current.dispatcher.executorService.shutdownNow()
        current = socket()
        server.enqueue(MockResponse().setBody("""{"ok":true,"pid":12,"daemonVersion":"1","protocolVersion":1}"""))
        server.enqueue(MockResponse().setBody("""{"revision":1,"runtime":{"state":"stopped"}}"""))
        guarded.stopRuntime()
        assertEquals("/ksu/ping", server.takeRequest().path)
        assertEquals("/ksu/runtime/stop", server.takeRequest().path)
        current.dispatcher.executorService.shutdown()
    }

    @Test
    fun `late compatible ping cannot authorize a write after a newer incompatible ping`() =
        checkOverlappingPings(oldVersion = 1, latestVersion = 99)

    @Test
    fun `late incompatible ping cannot block a write after a newer compatible ping`() =
        checkOverlappingPings(oldVersion = 99, latestVersion = 1)

    private fun checkOverlappingPings(oldVersion: Int, latestVersion: Int) = runBlocking {
        // Keep the production base URL and protocol guard. Only redirect transport
        // to the fixture, using the same pool for both pings and the actual POST.
        val socket = okHttp.newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        val guarded = KsuDaemonClient(clientProvider = { socket })
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/ksu/ping" -> {
                    val version = if (firstEntered.count > 0) {
                        firstEntered.countDown()
                        releaseFirst.await(10, TimeUnit.SECONDS)
                        oldVersion
                    } else latestVersion
                    MockResponse().setBody("""{"ok":true,"pid":42,"daemonVersion":"1","protocolVersion":$version}""")
                }
                "/ksu/runtime/stop" -> MockResponse().setBody("""{"revision":7,"runtime":{"state":"stopped"}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val older = async(Dispatchers.IO) { runCatching { guarded.ping() } }
        try {
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val latest = runCatching { guarded.ping() }
            assertTrue("the first ping must still be held", !older.isCompleted)
            if (latestVersion == 1) {
                assertEquals(1, latest.getOrThrow().protocolVersion)
            } else {
                assertEquals("unsupported_protocol", (latest.exceptionOrNull() as? KsuHttpException)?.errorKind)
            }
        } finally {
            releaseFirst.countDown()
        }
        // The old caller may receive stale_connection. Its receipt must have
        // finished processing before the write so a late cache update is visible.
        older.await()
        repeat(2) { assertEquals("/ksu/ping", server.takeRequest(5, TimeUnit.SECONDS)?.path) }
        val write = runCatching { guarded.stopRuntime() }
        if (latestVersion == 1) {
            assertEquals(7L, write.getOrThrow().revision)
            assertEquals(3, server.requestCount)
            val post = server.takeRequest(5, TimeUnit.SECONDS)
            assertEquals("POST", post?.method)
            assertEquals("/ksu/runtime/stop", post?.path)
        } else {
            assertEquals("unsupported_protocol", (write.exceptionOrNull() as? KsuHttpException)?.errorKind)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `ping rejects ok false and missing daemon fields`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":false,"pid":123,"daemonVersion":"0.1.0"}"""))
        val okFalse = runCatching { client.ping() }.exceptionOrNull()
        assertTrue(okFalse is KsuHttpException)
        assertEquals("invalid_ping", (okFalse as KsuHttpException).errorKind)

        server.enqueue(MockResponse().setBody("""{}"""))
        val empty = runCatching { client.ping() }.exceptionOrNull()
        assertTrue(empty is KsuHttpException)
        assertEquals("invalid_ping", (empty as KsuHttpException).errorKind)
    }

    @Test
    fun `traffic websocket handles peer close frame cleanly via onClosing`() = runBlocking {
        val peerClosed = java.util.concurrent.CountDownLatch(1)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"up":1,"down":2,"upTotal":3,"downTotal":4}""")
                        webSocket.close(1000, "peer_closing")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        peerClosed.countDown()
                    }
                },
            ),
        )
        val collected = mutableListOf<io.github.bryanheby.meowz.android.aidl.TrafficStats>()
        withTimeout(5_000) {
            client.observeTrafficWebSocket().collect { collected.add(it) }
        }
        assertEquals(1, collected.size)
        assertTrue(peerClosed.await(2, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `createKsuOkHttpClient preserves 20s pingInterval and raised maxRequestsPerHost`() {
        val ksuClient = createKsuOkHttpClient("/dev/null/test.sock")
        assertEquals(20_000, ksuClient.pingIntervalMillis)
        assertEquals(16, ksuClient.dispatcher.maxRequestsPerHost)
        ksuClient.dispatcher.executorService.shutdownNow()
    }
}
