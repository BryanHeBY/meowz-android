package io.github.bryanheby.meowz.android.ksu

import android.net.LocalSocket
import android.net.LocalSocketAddress
import io.github.bryanheby.meowz.android.api.MeowzAndroidApi
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol

/** Raised when the peer behind the daemon Unix domain socket is not UID 0. */
class KsuPeerAuthException(
    val actualUid: Int,
    message: String = "Refusing daemon socket peer with unexpected UID $actualUid (expected 0)",
) : IOException(message)

internal fun verifyDaemonPeerUid(uid: Int) {
    if (uid != 0) throw KsuPeerAuthException(uid)
}

/** Prevents OkHttp from performing DNS lookups for the synthetic `meowz.local` authority. */
object UnixLocalDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getLoopbackAddress())
}

/**
 * OkHttp [SocketFactory] speaking over a filesystem Unix domain socket and
 * asserting `peerCredentials.uid == 0` strictly before any bytes are sent.
 */
class PeerVerifiedLocalSocketFactory(
    private val socketPath: String,
) : SocketFactory() {
    override fun createSocket(): Socket = PeerVerifiedLocalSocket(socketPath)

    override fun createSocket(host: String?, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(MeowzAndroidApi.UNIX_HOST, 80)) }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(MeowzAndroidApi.UNIX_HOST, 80)) }

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket(address, port)
}

private class PeerVerifiedLocalSocket(
    private val socketPath: String,
) : Socket() {
    private val local = LocalSocket(LocalSocket.SOCKET_STREAM)
    @Volatile private var connected = false
    @Volatile private var closed = false
    @Volatile private var inputShutdown = false
    @Volatile private var outputShutdown = false
    @Volatile private var readTimeoutMs = 0

    override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        if (closed) throw IOException("Socket is closed")
        try {
            local.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val peerUid = local.peerCredentials?.uid ?: -1
            verifyDaemonPeerUid(peerUid)
            if (readTimeoutMs > 0) {
                runCatching { local.soTimeout = readTimeoutMs }
            }
            connected = true
        } catch (e: IOException) {
            runCatching { local.close() }
            closed = true
            throw e
        } catch (e: SecurityException) {
            runCatching { local.close() }
            closed = true
            throw IOException("Permission denied connecting to $socketPath", e)
        }
    }

    override fun bind(bindpoint: SocketAddress?) = Unit

    override fun getInputStream(): InputStream = local.inputStream

    override fun getOutputStream(): OutputStream = local.outputStream

    override fun setSoTimeout(timeout: Int) {
        readTimeoutMs = timeout
        if (!closed) {
            runCatching { local.soTimeout = timeout }
        }
    }

    override fun getSoTimeout(): Int = if (closed) 0 else runCatching { local.soTimeout }.getOrDefault(readTimeoutMs)

    override fun shutdownInput() {
        inputShutdown = true
        if (!closed) runCatching { local.shutdownInput() }
    }

    override fun shutdownOutput() {
        outputShutdown = true
        if (!closed) runCatching { local.shutdownOutput() }
    }

    override fun close() {
        if (closed) return
        closed = true
        connected = false
        local.close()
    }

    override fun isConnected(): Boolean = connected && !closed

    override fun isBound(): Boolean = connected

    override fun isClosed(): Boolean = closed

    override fun isInputShutdown(): Boolean = inputShutdown

    override fun isOutputShutdown(): Boolean = outputShutdown

    override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()

    override fun getLocalAddress(): InetAddress = InetAddress.getLoopbackAddress()

    override fun getPort(): Int = 80

    override fun getLocalPort(): Int = 0

    override fun getRemoteSocketAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 80)

    override fun getLocalSocketAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 0)

    // TCP-only options are safe no-ops on AF_UNIX stream sockets.
    override fun setTcpNoDelay(on: Boolean) = Unit
    override fun getTcpNoDelay(): Boolean = true
    override fun setKeepAlive(on: Boolean) = Unit
    override fun getKeepAlive(): Boolean = false
    override fun setReuseAddress(on: Boolean) = Unit
    override fun getReuseAddress(): Boolean = false
    override fun setSoLinger(on: Boolean, linger: Int) = Unit
    override fun getSoLinger(): Int = -1
    override fun setSendBufferSize(size: Int) {
        if (!closed) runCatching { local.sendBufferSize = size }
    }
    override fun getSendBufferSize(): Int =
        if (closed) 0 else runCatching { local.sendBufferSize }.getOrDefault(0)
    override fun setReceiveBufferSize(size: Int) {
        if (!closed) runCatching { local.receiveBufferSize = size }
    }
    override fun getReceiveBufferSize(): Int =
        if (closed) 0 else runCatching { local.receiveBufferSize }.getOrDefault(0)
    override fun setOOBInline(on: Boolean) = Unit
    override fun getOOBInline(): Boolean = false
    override fun setTrafficClass(tc: Int) = Unit
    override fun getTrafficClass(): Int = 0
}

fun createKsuOkHttpClient(socketPath: String): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
    .socketFactory(PeerVerifiedLocalSocketFactory(socketPath))
    .dns(UnixLocalDns)
    .protocols(listOf(Protocol.HTTP_1_1))
    .connectTimeout(3, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .pingInterval(20, TimeUnit.SECONDS)
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .build()
