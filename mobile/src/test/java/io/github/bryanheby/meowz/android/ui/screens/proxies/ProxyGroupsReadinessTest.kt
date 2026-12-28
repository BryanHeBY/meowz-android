package io.github.bryanheby.meowz.android.ui.screens.proxies

import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.api.ControllerAccess
import io.github.bryanheby.meowz.android.api.ControllerStatus
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.vpn.ServiceState as State
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.runningVpn
import io.github.bryanheby.meowz.android.vpn.VpnLifecycle
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProxyGroupsReadinessTest {
    private val lifecycle = MutableStateFlow(VpnLifecycle(state = State.Connecting, profileId = 9))
    private val selected = MutableStateFlow<ProfileRecord?>(ProfileRecord(id = 99, name = "Selected"))
    private val writes = AtomicInteger()
    private val configs = AtomicInteger()
    private val selectedEvents = CopyOnWriteArrayList<String>()
    private val saved = CopyOnWriteArrayList<Pair<Long, String>>()
    private lateinit var viewModel: ProxyGroupsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        runBlocking {
            if (::viewModel.isInitialized) viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
        Dispatchers.resetMain()
    }

    @Test
    fun `startup recovery and a rejected selection show feedback without replaying or saving the PUT`() = runBlocking {
        show(selectionCode = { 400 }, failFirstConfig = true)
        assertTrue(viewModel.uiState.value.groups.isEmpty())
        assertEquals(0, configs.get())
        lifecycle.value = running("first")
        awaitGroups()
        assertTrue(configs.get() >= 2)

        val notice = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(3_000) { viewModel.selectionFailed.first() }
        }
        viewModel.onSelectNode("Proxy", "b")
        notice.await()
        awaitGroups()

        assertEquals(1, writes.get())
        assertTrue(saved.isEmpty())
        assertTrue(selectedEvents.isEmpty())
        assertEquals("a", viewModel.uiState.value.groups.single().now)
    }

    @Test
    fun `a successful pick is saved against the running profile even when selection changed`() = runBlocking {
        show(selectionCode = { 204 })
        lifecycle.value = running("first")
        awaitGroups()
        viewModel.onSelectNode("Proxy", "b")
        withTimeout(3_000) {
            while (saved.isEmpty()) kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf(9L to "b"), saved.toList())
    }

    @Test
    fun `a listener that recovers with no groups becomes ready with no available actions`() = runBlocking {
        show(selectionCode = { 204 }, failFirstConfig = true, emptyGroups = true)
        assertEquals(0, configs.get())
        lifecycle.value = running("first")
        val empty = withTimeout(3_000) { viewModel.uiState.first { it.status == ControllerStatus.Ready } }
        assertEquals(2, configs.get())
        assertTrue(empty.groups.isEmpty())
        viewModel.onSelectNode("Proxy", "b")
        viewModel.onTestGroup("Proxy")
        assertEquals(0, writes.get())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a failed refresh keeps the groups until a successful empty response clears them`() = runBlocking {
        val reads = AtomicInteger()
        show(selectionCode = { 204 }) { _, path ->
            if (path != "/proxies") null else when (reads.incrementAndGet()) {
                2 -> 503 to ""
                3 -> 200 to """{"proxies":{}}"""
                else -> null
            }
        }
        lifecycle.value = running("first")
        val initial = awaitGroups()

        viewModel.onRetry()
        val stale = withTimeout(3_000) { viewModel.uiState.first { it.status == ControllerStatus.Stale } }
        assertEquals(initial.groups, stale.groups)

        viewModel.onRetry()
        val empty = withTimeout(3_000) { viewModel.uiState.first { it.status == ControllerStatus.Ready } }
        assertTrue(empty.groups.isEmpty())
    }

    @Test
    fun `a same profile reconnect without a stopping event cannot reuse stale groups`() = runBlocking {
        val reads = AtomicInteger()
        show(selectionCode = { 204 }) { _, path ->
            if (path == "/proxies" && reads.incrementAndGet() > 1) 503 to "" else null
        }
        lifecycle.value = running("first")
        awaitGroups()
        viewModel.onToggleExpanded("Proxy")
        val stale = withTimeout(3_000) {
            viewModel.uiState.first { it.status == ControllerStatus.Stale && it.expandedGroup == "Proxy" }
        }
        assertTrue(stale.groups.isNotEmpty())

        lifecycle.value = running("second")
        val failed = withTimeout(3_000) {
            viewModel.uiState.first { it.status == ControllerStatus.Failed && it.expandedGroup == null }
        }
        assertTrue(failed.groups.isEmpty())
    }

    @Test
    fun `a successful PUT response from before a same profile restart has no completion side effects`() = runBlocking {
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answered = CountDownLatch(1)
        show(selectionCode = {
            requested.countDown()
            check(release.await(4, TimeUnit.SECONDS))
            answered.countDown()
            204
        })
        lifecycle.value = running("first")
        awaitGroups()
        viewModel.onSelectNode("Proxy", "b")
        try {
            withContext(Dispatchers.IO) { assertTrue(requested.await(3, TimeUnit.SECONDS)) }
            lifecycle.value = VpnLifecycle(state = State.Stopping)
            lifecycle.value = running("second")
            awaitGroups()
        } finally {
            release.countDown()
        }
        withContext(Dispatchers.IO) { assertTrue(answered.await(3, TimeUnit.SECONDS)) }
        assertEquals(1, writes.get())
        assertTrue(saved.isEmpty())
        assertTrue(selectedEvents.isEmpty())
    }

    @Test
    fun `dialer labels use the running profile rather than the selection`() = runBlocking {
        val queried = CopyOnWriteArrayList<Long>()
        show(selectionCode = { 204 }, loadProfileYaml = { id ->
            queried += id
            "proxies:\n  - { name: a, type: socks5, dialer-proxy: Relay-$id }\n" +
                "  - { name: b, type: socks5, dialer-proxy: Not-B }\n" +
                "  - { name: c, type: socks5, dialer-proxy: Not-C }"
        })
        lifecycle.value = running("first")
        val groups = awaitGroups().groups
        assertEquals(listOf(9L), queried.toList())
        val nodes = groups.single().nodes.associateBy { it.name }
        assertEquals("Relay-9", nodes.getValue("a").dialer)
        assertEquals(null, nodes.getValue("b").dialer) // same-name provider leaf
        assertEquals(null, nodes.getValue("c").dialer) // legacy/unknown source
    }

    @Test
    fun `node samples survive a later member failure retest failure and stale list`() = runBlocking {
        val rejectRefresh = java.util.concurrent.atomic.AtomicBoolean(false)
        show(selectionCode = { 204 }, groupType = "URLTest", respond = { method, path ->
            when {
                path == "/proxies" && rejectRefresh.get() -> 503 to ""
                method == "DELETE" && path == "/proxies/Proxy" -> 204 to ""
                path == "/proxies/a/delay" -> 200 to """{"delay":2470}"""
                path == "/proxies/b/delay" -> 401 to ""
                path == "/proxies/c/delay" -> 200 to """{"delay":80}"""
                path == "/proxies/Proxy/delay" -> {
                    rejectRefresh.set(true)
                    502 to ""
                }
                else -> null
            }
        })
        lifecycle.value = running("first")
        awaitGroups()
        viewModel.onTestGroup("Proxy")
        val stale = withTimeout(3_000) { viewModel.uiState.first { it.status == ControllerStatus.Stale } }
        val group = stale.groups.single()
        assertEquals(true, group.testRetestFailed)
        assertEquals(null, group.testProgress)
        assertEquals(mapOf("a" to NodeDelay.Measured(2470), "b" to NodeDelay.Failed, "c" to NodeDelay.Measured(80)),
            group.nodes.associate { it.name to it.delay })
    }

    @Test
    fun `replacing a latency run ignores a late response from the cancelled call`() = runBlocking {
        val firstCall = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val lateReply = CountDownLatch(1)
        val count = AtomicInteger()
        show(selectionCode = { 204 }, respond = { _, path ->
            when (path) {
                "/proxies/a/delay" -> if (count.incrementAndGet() == 1) {
                    firstCall.countDown()
                    check(releaseFirst.await(4, TimeUnit.SECONDS))
                    lateReply.countDown()
                    200 to """{"delay":999}"""
                } else 200 to """{"delay":77}"""
                "/proxies/b/delay", "/proxies/c/delay" -> 200 to """{"delay":42}"""
                else -> null
            }
        })
        lifecycle.value = running("first")
        awaitGroups()
        viewModel.onTestGroup("Proxy")
        try {
            withContext(Dispatchers.IO) { assertTrue(firstCall.await(3, TimeUnit.SECONDS)) }
            viewModel.onTestGroup("Proxy")
            withTimeout(3_000) {
                viewModel.uiState.first { state ->
                    state.groups.singleOrNull()?.nodes?.firstOrNull { it.name == "a" }?.delay == NodeDelay.Measured(77)
                }
            }
        } finally {
            releaseFirst.countDown()
        }
        withContext(Dispatchers.IO) { assertTrue(lateReply.await(3, TimeUnit.SECONDS)) }
        assertEquals(NodeDelay.Measured(77), viewModel.uiState.value.groups.single().nodes.first { it.name == "a" }.delay)
    }

    @Test
    fun `selector refresh does not clear successes when the last node times out`() = runBlocking {
        val releaseTimeout = CountDownLatch(1)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val refreshed = CountDownLatch(1)
        show(selectionCode = { 204 }, respond = { _, path ->
            when (path) {
                "/proxies/a/delay" -> 200 to """{"delay":1135}"""
                "/proxies/b/delay" -> 503 to ""
                "/proxies/c/delay" -> {
                    check(releaseTimeout.await(4, TimeUnit.SECONDS))
                    finished.set(true)
                    504 to ""
                }
                "/proxies" -> if (finished.get()) {
                    refreshed.countDown()
                    200 to """{"proxies":{"Proxy":{"type":"Selector","all":["a","b","c"],"now":"b"},
                        "a":{"type":"Socks5","history":[{"time":"2026-12-11T08:18:00Z","delay":0}]},
                        "b":{"type":"Socks5"},"c":{"type":"Socks5"}}}"""
                } else null
                else -> null
            }
        })
        lifecycle.value = running("first")
        awaitGroups()
        viewModel.onTestGroup("Proxy")
        try {
            withTimeout(3_000) {
                viewModel.uiState.first {
                    it.groups.singleOrNull()?.nodes?.firstOrNull()?.delay == NodeDelay.Measured(1135)
                }
            }
        } finally {
            releaseTimeout.countDown()
        }
        withContext(Dispatchers.IO) { assertTrue(refreshed.await(3, TimeUnit.SECONDS)) }
        val group = withTimeout(3_000) {
            viewModel.uiState.first { it.groups.singleOrNull()?.now == "b" }.groups.single()
        }
        assertEquals(null, group.testProgress)
        assertEquals(
            listOf(NodeDelay.Measured(1135), NodeDelay.Failed, NodeDelay.TimedOut),
            group.nodes.map { it.delay },
        )
    }

    @Test
    fun `collapsed group capability follows the controller after a deleted or rejected profile`() = runBlocking {
        val probes = AtomicInteger()
        selected.value = null
        show(selectionCode = { 204 }, groupType = "LoadBalance", loadProfileYaml = { null }) { _, path ->
            if (path != "/group/Proxy/adaptive") null else {
                probes.incrementAndGet()
                200 to """{"members":[{"name":"a","share":1.0}]}"""
            }
        }
        lifecycle.value = running("current")
        val shown = awaitGroups()
        assertEquals(null, shown.expandedGroup)
        assertEquals("a", shown.groups.single().adaptive?.members?.single()?.name)
        assertEquals(1, probes.get())
    }

    @Test
    fun `an uninstalled adaptive draft cannot enable testing on an ordinary group`() = runBlocking {
        show(
            selectionCode = { 204 }, groupType = "LoadBalance",
            loadProfileYaml = { "proxy-groups:\n  - {name: Proxy, type: load-balance, strategy: adaptive}" },
        ) { _, path -> if (path == "/group/Proxy/adaptive") 404 to "" else null }
        lifecycle.value = running("current")
        val group = awaitGroups().groups.single()
        assertEquals(null, group.adaptive)
        viewModel.onDeepTest("Proxy", null, true, false, false)
        assertTrue(viewModel.deepError.value)
    }

    private fun show(
        selectionCode: () -> Int,
        failFirstConfig: Boolean = false,
        emptyGroups: Boolean = false,
        loadProfileYaml: suspend (Long) -> String? = { null },
        groupType: String = "Selector",
        respond: (String, String) -> Pair<Int, String>? = { _, _ -> null },
    ) {
        val api = MeowzAndroidApi.SessionFactory(
            baseClient = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val (code, body) = respond(request.method, request.url.encodedPath) ?: when {
                    request.method == "PUT" -> {
                        writes.incrementAndGet()
                        selectionCode() to ""
                    }
                    request.url.encodedPath == "/configs" -> {
                        if (configs.incrementAndGet() == 1 && failFirstConfig) throw IOException("not listening")
                        200 to """{"mode":"rule"}"""
                    }
                    request.url.encodedPath == "/providers/proxies" -> 200 to """{"providers":{}}"""
                    request.url.encodedPath == "/api/proxy-groups" -> 200 to "[]"
                    emptyGroups -> 200 to """{"proxies":{}}"""
                    else -> 200 to (
                        """{"proxies":{"Proxy":{"type":"$groupType","all":["a","b","c"],"now":"a"},""" +
                            """"a":{"type":"Socks5","provider-name":""},""" +
                            """"b":{"type":"Socks5","provider-name":"airport"},""" +
                            """"c":{"type":"Socks5"}}}"""
                    )
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                    .message("test").body(body.toResponseBody()).build()
            }.build(),
        )
        viewModel = ProxyGroupsViewModel(
            ControllerAccess(lifecycle), selected, api::forSession, {}, { selectedEvents += it },
            { id, node, isCurrent -> if (isCurrent()) saved += id to node },
            loadProfileYaml = loadProfileYaml,
        )
        viewModel.viewModelScope.launch { viewModel.uiState.collect {} }
    }

    private suspend fun awaitGroups() = withTimeout(3_000) {
        viewModel.uiState.first { it.status == ControllerStatus.Ready && it.groups.isNotEmpty() }
    }

    private fun running(id: String) = runningVpn(id, profileId = 9)
}
