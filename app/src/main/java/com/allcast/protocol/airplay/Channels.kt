package com.allcast.protocol.airplay

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** What Allcast says about itself to receivers: its own name, nothing borrowed from Apple devices. */
object SenderIdentity {
    /**
     * The AirPlay protocol version announced in `User-Agent`, the form every sender uses (OwnTone, an open-source
     * server, sends `AirPlay/999.0.0`); receivers have started to check it (HomePod OS 27). It names a protocol
     * version, not a device: no Apple model, OS or build is ever sent.
     */
    const val USER_AGENT = "AirPlay/870.14.1"
    const val CLIENT_NAME = "Allcast"

    /**
     * A random, locally administered MAC-like id for this app run (the session SETUP's `deviceID`): not the phone's
     * address, not kept.
     */
    val deviceId: String by lazy {
        val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
        b[0] = ((b[0].toInt() and 0xFC) or 0x02).toByte()
        b.joinToString(":") { "%02X".format(it) }
    }
}

/** Opens a TCP connection (bound to [local] when given, so it leaves through the Wi-Fi). */
fun interface SocketFactory {
    fun connect(host: String, port: Int, local: InetAddress?, timeoutMs: Int): Socket

    companion object {
        val Default = SocketFactory { host, port, local, timeoutMs ->
            Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                if (local != null) bind(InetSocketAddress(local, 0))
                connect(InetSocketAddress(host, port), timeoutMs)
            }
        }
    }
}

/**
 * The control connection to a receiver (TCP 7000): one request at a time, answered in order. RTSP methods
 * (`SETUP`, `RECORD`, `SET_PARAMETER`…) and HTTP ones (`POST /pair-setup`, `/play`, `GET /playback-info`) share it;
 * after pair-verify every byte is HAP-encrypted.
 */
class ControlChannel(private val socket: Socket, readTimeoutMs: Int = 10_000) : Closeable {
    private val stream = MessageStream(socket.getInputStream(), socket.getOutputStream())
    private val mutex = Mutex()
    private var cseq = 0
    private val random = SecureRandom()
    private val dacpId = "%016X".format(random.nextLong())
    private val activeRemote = (random.nextInt().toLong() and 0xFFFFFFFFL).toString()
    @Volatile var closed = false
        private set

    /** The RTSP session URI: `rtsp://<our address>/<session number>` (pyatv, OwnTone). */
    val sessionUri: String = "rtsp://${socket.localAddress.hostAddress}/${random.nextInt(Int.MAX_VALUE)}"
    val localAddress: InetAddress get() = socket.localAddress
    val remoteHost: String get() = socket.inetAddress.hostAddress ?: ""

    init {
        socket.soTimeout = readTimeoutMs
    }

    /** How long a response may take before the request fails with a timeout (pair-verify uses a shorter one). */
    var readTimeoutMs: Int
        get() = socket.soTimeout
        set(value) { runCatching { socket.soTimeout = value } }

    fun encrypt(cipher: HapCipher) {
        stream.cipher = cipher
    }

    val encrypted: Boolean get() = stream.cipher != null

    /**
     * Sends a request and waits for its response. [uri] null means the session URI. Throws IOException (timeout,
     * closed connection, a response that is not RTSP/HTTP).
     *
     * A blocking socket read does not see coroutine cancellation: by default a cancelled request still waits for its
     * answer (up to the read timeout), which keeps the connection usable. With [abortOnCancel] (the session's
     * teardown), cancelling the request closes the connection at once, so a `withTimeout` around it really returns
     * on time.
     */
    suspend fun request(
        method: String,
        uri: String? = null,
        body: ByteArray = ByteArray(0),
        contentType: String? = null,
        headers: List<Pair<String, String>> = emptyList(),
        protocol: String = RtspRequest.RTSP_1_0,
        abortOnCancel: Boolean = false,
    ): RtspResponse = mutex.withLock {
        if (!abortOnCancel) exchange(method, uri, body, contentType, headers, protocol)
        else coroutineScope {
            val finished = AtomicBoolean(false)
            val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) close()
                }
            }
            try {
                exchange(method, uri, body, contentType, headers, protocol)
            } finally {
                finished.set(true)
                watchdog.cancel()
            }
        }
    }

    private suspend fun exchange(
        method: String,
        uri: String?,
        body: ByteArray,
        contentType: String?,
        headers: List<Pair<String, String>>,
        protocol: String,
    ): RtspResponse =
        withContext(Dispatchers.IO) {
            if (closed) throw SocketException("closed")
            val h = Headers()
            h.set("CSeq", (cseq++).toString())
            h.set("User-Agent", SenderIdentity.USER_AGENT)
            h.set("X-Apple-Client-Name", SenderIdentity.CLIENT_NAME)
            h.set("DACP-ID", dacpId)
            h.set("Active-Remote", activeRemote)
            h.set("Client-Instance", dacpId)
            if (contentType != null) h.set("Content-Type", contentType)
            headers.forEach { (k, v) -> h.set(k, v) }
            val req = RtspRequest(method, uri ?: sessionUri, protocol, h, body)
            try {
                stream.write(RtspCodec.format(req))
                stream.readResponse()
            } catch (e: IOException) {
                close()
                throw e
            }
        }

    /** A plist request (`application/x-apple-binary-plist`). */
    suspend fun plist(
        method: String,
        uri: String?,
        body: Any,
        headers: List<Pair<String, String>> = emptyList(),
        protocol: String = RtspRequest.RTSP_1_0,
        abortOnCancel: Boolean = false,
    ) = request(method, uri, Plist.encodeBinary(body), BPLIST, headers, protocol, abortOnCancel)

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        const val BPLIST = "application/x-apple-binary-plist"
        const val TEXT_PARAMETERS = "text/parameters"
        const val OCTET_STREAM = "application/octet-stream"
    }
}

/**
 * The event connection the receiver reports on (`eventPort` of the session SETUP), HAP-encrypted with the
 * `Events-Salt` keys. The receiver sends requests (`POST /command` with a plist); each must be answered
 * `200 OK` or the receiver closes the session after about 30 s (pyatv `channels.py`).
 */
class EventChannel(
    private val socket: Socket,
    cipher: HapCipher,
    private val onRequest: (RtspRequest) -> Unit,
    private val onClosed: (IOException?) -> Unit,
) : Closeable {
    private val stream = MessageStream(socket.getInputStream(), socket.getOutputStream()).also { it.cipher = cipher }
    @Volatile private var closed = false

    fun start(): EventChannel {
        socket.soTimeout = 0
        thread(name = "allcast-airplay-events", isDaemon = true) { loop() }
        return this
    }

    private fun loop() {
        var error: IOException? = null
        try {
            while (!closed) {
                val req = stream.readRequest()
                val h = Headers()
                req.headers["CSeq"]?.let { h.set("CSeq", it) }
                h.set("Content-Length", "0")
                h.set("Audio-Latency", "0")
                req.headers["Server"]?.let { h.set("Server", it) }
                stream.write(RtspCodec.format(RtspResponse(req.protocol, 200, "OK", h)))
                runCatching { onRequest(req) }
            }
        } catch (e: IOException) {
            error = e
        }
        if (!closed) {
            closed = true
            runCatching { socket.close() }
            onClosed(error)
        }
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }
}

/**
 * The NTP-style timing port announced in the session SETUP (`timingProtocol: NTP`): the receiver sends 32-byte
 * requests (type 0x52) and gets our clock back (type 0xD3), as pyatv's `TimingServer` does. Without an answer some
 * receivers never start.
 */
class TimingResponder(bind: InetAddress?) : Closeable {
    private val socket = DatagramSocket(InetSocketAddress(bind, 0))
    val port: Int get() = socket.localPort
    @Volatile private var closed = false

    fun start(): TimingResponder {
        thread(name = "allcast-airplay-timing", isDaemon = true) {
            val buf = ByteArray(128)
            while (!closed) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    reply(buf.copyOf(p.length), System.currentTimeMillis())?.let {
                        socket.send(DatagramPacket(it, it.size, p.socketAddress))
                    }
                } catch (_: IOException) {
                    if (closed) break
                }
            }
        }
        return this
    }

    override fun close() {
        closed = true
        socket.close()
    }

    companion object {
        /** NTP seconds between 1900 and 1970. */
        private const val NTP_EPOCH_OFFSET = 2_208_988_800L

        /** The answer to a timing request, or null when [req] is not one. */
        fun reply(req: ByteArray, nowMs: Long): ByteArray? {
            if (req.size < 32 || (req[1].toInt() and 0x7F) != 0x52) return null
            val out = ByteArray(32)
            out[0] = req[0]
            out[1] = 0xD3.toByte()
            out[2] = 0; out[3] = 7
            // reference time = the request's send time; then receive and send times = now.
            System.arraycopy(req, 24, out, 8, 8)
            val now = ntp(nowMs)
            putLong(out, 16, now)
            putLong(out, 24, now)
            return out
        }

        fun ntp(ms: Long): Long {
            val sec = ms / 1000 + NTP_EPOCH_OFFSET
            val frac = ((ms % 1000) shl 32) / 1000
            return (sec shl 32) or frac
        }

        private fun putLong(b: ByteArray, off: Int, v: Long) {
            for (i in 0 until 8) b[off + i] = (v ushr (8 * (7 - i))).toByte()
        }
    }
}
