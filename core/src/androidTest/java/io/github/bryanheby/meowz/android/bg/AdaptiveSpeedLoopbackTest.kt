package io.github.bryanheby.meowz.android.bg

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.api.AdaptiveSpeedFailure
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import io.github.bryanheby.meowz.android.api.MeowzAndroidApiException
import io.github.bryanheby.meowz.android.api.adaptiveSpeedFailure
import io.github.bryanheby.meowz.android.database.ClashProfile
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The authenticated Android controller and real native transport, with no Internet targets. */
@RunWith(AndroidJUnit4::class)
class AdaptiveSpeedLoopbackTest {
    @Test fun authenticatedControllerRunsDownloadAndUploadThroughEachNamedMember() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Core.init(app)
        val directory = MeowzAndroidInstance.homeDir(app)
        val instance = MeowzAndroidInstance(ClashProfile(
            name = "Adaptive fixture",
            yamlContent = """
                proxies:
                  - {name: hy, type: direct}
                  - {name: nb, type: direct}
                proxy-groups:
                  - {name: adaptive fixture, type: load-balance, strategy: adaptive, proxies: [hy, nb], interval: 0}
                  - {name: other fixture, type: load-balance, strategy: adaptive, proxies: [hy, nb], interval: 0}
                rules: ["MATCH,DIRECT"]
            """.trimIndent(),
        ))
        val methods = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 30_000
                val observed = methods.submit<List<String>> {
                    List(4) {
                        listener.accept().use { socket ->
                            socket.soTimeout = 10_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val request = input.line().split(" ")
                            val headers = generateSequence { input.line().takeUnless(String::isEmpty) }.toList()
                            val output = socket.getOutputStream()
                            if (request[0] == "GET") {
                                output.write("HTTP/1.0 200 OK\r\nContent-Length: 1048576\r\n\r\n".toByteArray())
                                repeat(16) {
                                    output.write(ByteArray(65_536))
                                    output.flush()
                                    Thread.sleep(15)
                                }
                            } else {
                                assertEquals("POST", request[0])
                                val bytes = headers.single { it.startsWith("Content-Length:", ignoreCase = true) }
                                    .substringAfter(':').trim().toInt()
                                assertEquals(1_048_576, bytes)
                                val buffer = ByteArray(32 * 1024)
                                var received = 0
                                while (received < bytes) {
                                    val size = input.read(buffer, 0, minOf(buffer.size, bytes - received))
                                    assertTrue("body ended early", size > 0)
                                    received += size
                                }
                                Thread.sleep(275)
                                output.write("HTTP/1.0 204 No Content\r\n\r\n".toByteArray())
                            }
                            output.flush()
                            request[0] + " " + request[1]
                        }
                    }
                }
                withContext(Dispatchers.Main) { instance.start(directory, app) }
                val api = MeowzAndroidApi.SessionFactory().forEndpoint(checkNotNull(instance.controllerEndpoint))
                assertEquals(listOf("hy", "nb"), api.adaptiveStatus("adaptive fixture")!!.members.map { it.name })
                for (member in listOf("hy", "nb")) {
                    for (upload in listOf(false, true)) {
                        val answer = api.adaptiveSpeedTest(
                            "adaptive fixture", member, "http://127.0.0.1:${listener.localPort}/$member",
                            upload = upload, apply = member == "hy",
                        )
                        assertEquals(1_048_576L, answer.bytes)
                        assertTrue(answer.mbps > 0)
                        assertEquals(member == "hy", answer.applied)
                    }
                }
                assertEquals(listOf("GET /hy", "POST /hy", "GET /nb", "POST /nb"), observed.get(5, TimeUnit.SECONDS))
                assertTrue(api.adaptiveStatus("adaptive fixture")!!.members.all { it.tcpFraction != null })
                verifyCancellationAndContention(api)
                verifyUploadTimeoutAndNextMember(api)
            }
        } finally {
            methods.shutdownNow()
            withContext(Dispatchers.IO) { instance.stop() }
        }
    }

    private suspend fun verifyCancellationAndContention(api: MeowzAndroidApi) = coroutineScope {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 12_000
            val endpoint = "http://127.0.0.1:${listener.localPort}"
            val received = CountDownLatch(1)
            val server = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 10_000
                    val input = BufferedInputStream(socket.getInputStream())
                    assertEquals("GET /hold HTTP/1.0", input.line())
                    while (input.line().isNotEmpty()) Unit
                    received.countDown()
                    assertEquals(-1, input.read())
                }
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = BufferedInputStream(socket.getInputStream())
                    assertEquals("GET /restart HTTP/1.0", input.line())
                    while (input.line().isNotEmpty()) Unit
                    socket.getOutputStream().write("HTTP/1.0 200 OK\r\nContent-Length: 4\r\n\r\ntest".toByteArray())
                }
            }
            val held = async {
                speedFailure {
                    api.adaptiveSpeedTest("other fixture", "hy", "$endpoint/hold", upload = false, apply = false)
                }
            }
            withContext(Dispatchers.IO) { assertTrue(received.await(4, TimeUnit.SECONDS)) }
            assertEquals(AdaptiveSpeedFailure.Busy, speedFailure {
                api.adaptiveSpeedTest("adaptive fixture", "nb", "$endpoint/busy", upload = false, apply = false)
            })
            api.cancelAdaptiveSpeedTest("other fixture")
            assertEquals(AdaptiveSpeedFailure.Cancelled, held.await())
            val next = api.adaptiveSpeedTest("other fixture", "nb", "$endpoint/restart", upload = false, apply = false)
            assertEquals(4L, next.bytes)
            server.await()
        }
    }

    private suspend fun verifyUploadTimeoutAndNextMember(api: MeowzAndroidApi) = coroutineScope {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 12_000
            val endpoint = "http://127.0.0.1:${listener.localPort}"
            val server = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 10_000
                    val input = BufferedInputStream(socket.getInputStream())
                    assertEquals("POST /timeout HTTP/1.0", input.line())
                    while (input.line().isNotEmpty()) Unit
                    var bytes = 0
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                    }
                    assertEquals(1_048_576, bytes)
                }
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = BufferedInputStream(socket.getInputStream())
                    assertEquals("GET /next HTTP/1.0", input.line())
                    while (input.line().isNotEmpty()) Unit
                    socket.getOutputStream().write("HTTP/1.0 200 OK\r\nContent-Length: 4\r\n\r\nnext".toByteArray())
                }
            }
            val expected = if (InstrumentationRegistry.getArguments().getString("patchedKernel") == "true") {
                AdaptiveSpeedFailure.ReceiptTimeout
            } else AdaptiveSpeedFailure.UploadTimeout
            assertEquals(expected, speedFailure {
                api.adaptiveSpeedTest("adaptive fixture", "hy", "$endpoint/timeout", upload = true, apply = false)
            })
            val next = api.adaptiveSpeedTest("adaptive fixture", "nb", "$endpoint/next", upload = false, apply = false)
            assertEquals(4L, next.bytes)
            server.await()
        }
    }

    private suspend fun speedFailure(probe: suspend () -> Unit): AdaptiveSpeedFailure =
        (runCatching { probe() }.exceptionOrNull() as MeowzAndroidApiException).adaptiveSpeedFailure()

    private fun InputStream.line(): String = buildString {
        while (true) {
            val byte = read()
            check(byte >= 0) { "request headers ended early" }
            if (byte == '\n'.code) break
            if (byte != '\r'.code) append(byte.toChar())
        }
    }
}
