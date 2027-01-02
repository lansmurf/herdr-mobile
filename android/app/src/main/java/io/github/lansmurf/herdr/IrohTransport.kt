package io.github.lansmurf.herdr

import android.content.Context
import android.util.Log
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointBuilder
import computer.iroh.EndpointId
import computer.iroh.IrohAndroid
import computer.iroh.RecvStream
import computer.iroh.SendStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

object IrohTransport {
    const val INTERNAL_HOST = "iroh.herdr.internal"
    private val ALPN = "herdr/1".encodeToByteArray()
    private val ENDPOINT_ID_RE = Regex("^[0-9a-f]{64}$")
    private val LOOPBACK = InetAddress.getByAddress(INTERNAL_HOST, byteArrayOf(127, 0, 0, 1))

    private val contextInstalled = AtomicBoolean(false)
    private val transportScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val endpointMutex = Mutex()
    @Volatile
    private var endpoint: Endpoint? = null

    private val connections = ConcurrentHashMap<String, Connection>()
    private val lastActivityMs = ConcurrentHashMap<String, Long>()
    private val connectMutexes = ConcurrentHashMap<String, Mutex>()
    private val baseClients = ConcurrentHashMap<String, OkHttpClient>()

    private val syntheticDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(LOOPBACK)
    }

    fun init(context: Context) {
        if (contextInstalled.compareAndSet(false, true)) {
            try {
                IrohAndroid.installAndroidContext(context.applicationContext)
            } catch (e: Throwable) {
                contextInstalled.set(false)
                Log.w("Herdr", "Iroh Android context init failed", e)
            }
        }
    }

    fun isIrohEndpoint(endpointUrl: String): Boolean = parseEndpointId(endpointUrl) != null

    fun parseEndpointId(endpointUrl: String): String? {
        val trimmed = endpointUrl.trim()
        if (!trimmed.startsWith("iroh://", ignoreCase = true)) return null
        val id = trimmed.substring(7).trim().trimEnd('/').lowercase()
        return id.takeIf { ENDPOINT_ID_RE.matches(it) }
    }

    fun httpUrl(endpointUrl: String, pathAndQuery: String): String =
        if (isIrohEndpoint(endpointUrl)) "http://$INTERNAL_HOST$pathAndQuery"
        else "$endpointUrl$pathAndQuery"

    fun warmup() {
        transportScope.launch {
            runCatching { getEndpoint() }
        }
    }

    fun onForeground() {
        val now = System.currentTimeMillis()
        for ((id, conn) in connections.entries.toList()) {
            val last = lastActivityMs[id] ?: 0L
            if (conn.closeReason() != null || now - last > 20_000L) {
                evict(id, conn)
            }
        }
        onNetworkChanged()
    }

    fun evictEndpoint(endpointUrl: String) {
        val id = parseEndpointId(endpointUrl) ?: return
        connections[id]?.let { evict(id, it) }
    }

    fun onNetworkChanged() {
        val ep = endpoint ?: return
        if (ep.isClosed()) return
        transportScope.launch {
            try {
                ep.networkChange()
            } catch (e: Exception) {
                Log.w("Herdr", "Iroh networkChange failed", e)
            }
        }
    }

    fun clientFor(
        endpointId: String,
        connectTimeoutMs: Long = 15000L,
        readTimeoutMs: Long = 30000L,
        callTimeoutMs: Long = 75000L
    ): OkHttpClient {
        val cleanId = endpointId.lowercase()
        val base = baseClients.computeIfAbsent(cleanId) { id ->
            // Each HTTP request/SSE rides its own 0-RTT QUIC stream over the cached Connection.
            OkHttpClient.Builder()
                .socketFactory(IrohSocketFactory(id))
                .dns(syntheticDns)
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .protocols(listOf(Protocol.HTTP_1_1))
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .build()
        }
        return base.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .build()
    }

    private suspend fun getEndpoint(): Endpoint {
        endpoint?.takeIf { !it.isClosed() }?.let { return it }
        return endpointMutex.withLock {
            endpoint?.takeIf { !it.isClosed() }?.let { return@withLock it }
            val builder = EndpointBuilder()
            builder.applyN0()
            val bound = builder.bind()
            // Wait briefly for home relay bootstrap so first dial via pkarr/DNS succeeds cleanly.
            withTimeoutOrNull(2500L) { bound.online() }
            endpoint = bound
            bound
        }
    }

    internal suspend fun openBiStream(endpointId: String, connectTimeoutMs: Long): BiStream {
        connections[endpointId]?.let { existing ->
            if (existing.closeReason() == null) {
                try {
                    val bi = existing.openBi()
                    lastActivityMs[endpointId] = System.currentTimeMillis()
                    return bi
                } catch (_: Exception) {
                    evict(endpointId, existing)
                }
            } else {
                evict(endpointId, existing)
            }
        }

        val lock = connectMutexes.computeIfAbsent(endpointId) { Mutex() }
        val conn = lock.withLock {
            connections[endpointId]?.let { existing ->
                if (existing.closeReason() == null) return@withLock existing
                evict(endpointId, existing)
            }
            val ep = getEndpoint()
            val epId = EndpointId.fromString(endpointId)
            val addr = EndpointAddr(epId, null, emptyList())
            val timeout = if (connectTimeoutMs > 0L) connectTimeoutMs else 12000L
            val fresh = withTimeout(timeout) { ep.connect(addr, ALPN) }
            connections[endpointId] = fresh
            lastActivityMs[endpointId] = System.currentTimeMillis()
            fresh
        }

        return try {
            val bi = conn.openBi()
            lastActivityMs[endpointId] = System.currentTimeMillis()
            bi
        } catch (e: Exception) {
            evict(endpointId, conn)
            throw e
        }
    }

    private fun evict(endpointId: String, conn: Connection) {
        if (connections.remove(endpointId, conn)) {
            lastActivityMs.remove(endpointId)
            transportScope.launch { runCatching { conn.close() } }
        }
    }

    private class IrohSocketFactory(private val endpointId: String) : SocketFactory() {
        override fun createSocket(): Socket = IrohSocket(endpointId)
        override fun createSocket(host: String, port: Int): Socket =
            IrohSocket(endpointId).apply { connect(null, 15000) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int): Socket =
            IrohSocket(endpointId).apply { connect(null, 15000) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            createSocket(address, port)
    }

    private class IrohSocket(private val endpointId: String) : Socket() {
        private val socketScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val readTimeoutMs = AtomicInteger(0)
        private val closed = AtomicBoolean(false)
        private val inputClosed = AtomicBoolean(false)
        private val outputClosed = AtomicBoolean(false)
        @Volatile
        private var connected = false

        @Volatile
        private var biStream: BiStream? = null
        @Volatile
        private var sendStream: SendStream? = null
        @Volatile
        private var recvStream: RecvStream? = null

        private val input = IrohInputStream()
        private val output = IrohOutputStream()

        private fun <T> awaitSocket(block: suspend CoroutineScope.() -> T): T {
            if (closed.get()) throw SocketException("Iroh socket closed")
            val deferred = socketScope.async(block = block)
            return try {
                runBlocking { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                deferred.cancel()
                throw SocketTimeoutException("Iroh stream timed out")
            } catch (e: CancellationException) {
                deferred.cancel()
                throw SocketException("Iroh socket closed")
            } catch (e: InterruptedException) {
                deferred.cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Iroh stream interrupted")
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                if (closed.get()) throw SocketException("Iroh socket closed")
                throw IOException(e.message ?: "Iroh stream error", e)
            }
        }

        override fun connect(endpoint: SocketAddress?) = connect(endpoint, 15000)

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val timeoutMs = if (timeout > 0) timeout.toLong() else 15000L
            val bi = awaitSocket { openBiStream(endpointId, timeoutMs) }
            biStream = bi
            sendStream = bi.send()
            recvStream = bi.recv()
            connected = true
        }

        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output

        override fun getSoTimeout(): Int = readTimeoutMs.get()
        override fun setSoTimeout(timeout: Int) { readTimeoutMs.set(timeout) }

        override fun isConnected(): Boolean = connected && !closed.get()
        override fun isClosed(): Boolean = closed.get()
        override fun isInputShutdown(): Boolean = inputClosed.get() || closed.get()
        override fun isOutputShutdown(): Boolean = outputClosed.get() || closed.get()

        override fun getInetAddress(): InetAddress = LOOPBACK
        override fun getLocalAddress(): InetAddress = LOOPBACK
        override fun getPort(): Int = 80
        override fun getLocalPort(): Int = 0
        override fun setTcpNoDelay(on: Boolean) {}
        override fun getTcpNoDelay(): Boolean = true
        override fun setKeepAlive(on: Boolean) {}
        override fun getKeepAlive(): Boolean = true

        override fun shutdownInput() {
            if (inputClosed.compareAndSet(false, true)) {
                val r = recvStream
                transportScope.launch { runCatching { r?.stop(0uL) } }
            }
        }

        override fun shutdownOutput() {
            if (outputClosed.compareAndSet(false, true)) {
                val s = sendStream
                transportScope.launch { runCatching { s?.finish() } }
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                socketScope.cancel()
                val s = sendStream
                val r = recvStream
                val bi = biStream
                sendStream = null
                recvStream = null
                biStream = null
                transportScope.launch {
                    runCatching { s?.finish() }
                    runCatching { r?.stop(0uL) }
                    runCatching { s?.close() }
                    runCatching { r?.close() }
                    runCatching { bi?.close() }
                }
            }
        }

        private inner class IrohInputStream : InputStream() {
            private var pending: ByteArray? = null
            private var pendingOffset = 0
            private var eof = false

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (eof) return -1
                if (closed.get() || inputClosed.get()) throw SocketException("Iroh input closed")

                pending?.let { buf ->
                    val avail = buf.size - pendingOffset
                    if (avail > 0) {
                        val take = minOf(len, avail)
                        System.arraycopy(buf, pendingOffset, b, off, take)
                        pendingOffset += take
                        if (pendingOffset >= buf.size) {
                            pending = null
                            pendingOffset = 0
                        }
                        return take
                    }
                    pending = null
                    pendingOffset = 0
                }

                val r = recvStream ?: throw SocketException("Iroh stream not connected")
                val want = len.coerceIn(1, 65536).toUInt()
                val chunk = awaitSocket {
                    val t = readTimeoutMs.get()
                    if (t > 0) withTimeout(t.toLong()) { r.read(want) }
                    else r.read(want)
                }
                if (chunk.isEmpty()) {
                    eof = true
                    return -1
                }
                lastActivityMs[endpointId] = System.currentTimeMillis()
                val take = minOf(len, chunk.size)
                System.arraycopy(chunk, 0, b, off, take)
                if (take < chunk.size) {
                    pending = chunk
                    pendingOffset = take
                }
                return take
            }

            override fun close() { shutdownInput() }
        }

        private inner class IrohOutputStream : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 0) return
                if (closed.get() || outputClosed.get()) throw SocketException("Iroh output closed")
                val s = sendStream ?: throw SocketException("Iroh stream not connected")
                val payload = if (off == 0 && len == b.size) b.copyOf() else b.copyOfRange(off, off + len)
                awaitSocket { s.writeAll(payload) }
            }

            override fun close() { shutdownOutput() }
        }
    }
}
