package com.allcast.protocol.browser

import android.content.Context
import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastContext
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.MirrorSource
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.data.AppSettings
import com.allcast.stream.Aac
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpServer
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A real SPS/PPS (x264, High 3.0, 640×360). */
internal object TestH264 {
    val sps = hex("6764001eacb201405ff2e022000003000200000300781e2c5c90")
    val pps = hex("68ebc3cb22c0")
    val video = VideoFormat(640, 360, 30, 1_000_000, sps, pps)
    val audio = AudioFormat(48_000, 2, AudioCodec.Aac, Aac.config(48_000, 2), 128_000)

    private val start = byteArrayOf(0, 0, 0, 1)

    /** An access unit: SPS + PPS + an IDR slice for a key frame, a non-IDR slice otherwise (dummy slice data). */
    fun frame(key: Boolean, ptsUs: Long, generation: Int = 0): EncodedFrame {
        val slice = if (key) byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21) else byteArrayOf(0x41, 0x9A.toByte(), 0x21, 0x10)
        val data = if (key) start + sps + start + pps + start + slice else start + slice
        return EncodedFrame(Track.Video, data, ptsUs, key, generation)
    }

    fun audioFrame(ptsUs: Long) = EncodedFrame(Track.Audio, ByteArray(20) { 0x21 }, ptsUs, true)

    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** The capture, without Android: formats and frames are set by the test. */
internal class FakeSource(
    private val video: VideoFormat = TestH264.video,
    private val audio: AudioFormat? = TestH264.audio,
) : MirrorSource {
    override val bus = FrameBus()
    var request: StreamRequest? = null
    @Volatile var keyRequests = 0

    init {
        bus.keyFrameRequester = { keyRequests++ }
    }

    override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
        this.request = request
        bus.setVideoFormat(video)
        bus.setAudioFormat(audio)
        return CastResult.Ok(StreamFormat(video, audio))
    }

    override fun requestKeyFrame() = bus.requestKeyFrame()
    override fun setBitrate(bitsPerSecond: Int) {}
    override val stats: StateFlow<CaptureStats> = MutableStateFlow(CaptureStats())
}

/** What the core gives a protocol, on a loopback server. */
internal class FakeContext(private val server: HttpServer, override val job: CastJob = CastJob.Mirror) : CastContext {
    val leases = ArrayList<HttpLease>()
    override val android: Context get() = throw UnsupportedOperationException("no Android in this test")
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override val settings = AppSettings()
    override val localAddress: String? = "127.0.0.1"
    override fun progress(step: ConnectStep) {}
    override suspend fun requestPin(attempt: Int): String? = null
    override suspend fun http(): CastResult<HttpLease> = CastResult.Ok(server.lease().also { leases += it })
}

/** The real page, read from the source tree (the tests run in the app module's directory). */
internal fun pageBytes(): ByteArray {
    val candidates = listOf("src/main/assets/browser/index.html", "app/src/main/assets/browser/index.html")
    return candidates.map(::File).first { it.exists() }.readBytes()
}

internal fun protocol(): BrowserProtocol = BrowserProtocol({ pageBytes() }, { System.nanoTime() / 1_000_000 })

/** A minimal WebSocket client (RFC 6455, masked frames) for the tests. */
internal class WsClient(port: Int, path: String, origin: String? = null) : Closeable {
    sealed interface Msg {
        data class Text(val text: String) : Msg
        class Binary(val bytes: ByteArray) : Msg
        data class Close(val code: Int) : Msg
    }

    private val socket = Socket("127.0.0.1", port).apply { soTimeout = 5000 }
    private val input: InputStream = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    val status: Int

    init {
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val req = buildString {
            append("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n")
            if (origin != null) append("Origin: $origin\r\n")
            append("\r\n")
        }
        output.write(req.toByteArray(Charsets.ISO_8859_1))
        output.flush()
        val statusLine = line()
        status = statusLine.split(' ')[1].toInt()
        while (line().isNotEmpty()) Unit
    }

    private fun line(): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(c.toChar())
        }
    }

    fun sendText(text: String) = frame(0x1, text.toByteArray(Charsets.UTF_8))

    fun sendClose() = frame(0x8, byteArrayOf(0x03, 0xE8.toByte()))

    @Synchronized
    private fun frame(op: Int, payload: ByteArray) {
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val head = when {
            payload.size < 126 -> byteArrayOf((0x80 or op).toByte(), (0x80 or payload.size).toByte())
            else -> byteArrayOf((0x80 or op).toByte(), (0x80 or 126).toByte(), (payload.size shr 8).toByte(), payload.size.toByte())
        }
        output.write(head + mask + ByteArray(payload.size) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() })
        output.flush()
    }

    /** The next message, or null when nothing came in [timeoutMs]. */
    fun read(timeoutMs: Int = 5000): Msg? {
        socket.soTimeout = timeoutMs
        val b0 = try { input.read() } catch (e: java.net.SocketTimeoutException) { return null }
        if (b0 < 0) return Msg.Close(1006)
        val b1 = input.read()
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = ((input.read() shl 8) or input.read()).toLong()
        else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or input.read().toLong() } }
        val payload = ByteArray(len.toInt())
        var n = 0
        while (n < payload.size) { val r = input.read(payload, n, payload.size - n); if (r < 0) throw EOFException(); n += r }
        return when (b0 and 0x0F) {
            0x1 -> Msg.Text(String(payload, Charsets.UTF_8))
            0x2 -> Msg.Binary(payload)
            0x8 -> Msg.Close(if (payload.size >= 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else 1005)
            else -> read(timeoutMs)
        }
    }

    /** Reads until a text message of type [t] comes (skipping others); fails after [timeoutMs]. */
    fun awaitText(t: String, timeoutMs: Long = 5000): Map<String, Any?> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val m = read(500) ?: continue
            if (m is Msg.Close) throw AssertionError("closed (${m.code}) while waiting for $t")
            if (m is Msg.Text) {
                val o = BrowserJson.read(m.text) ?: continue
                if (o["t"] == t) return o
            }
        }
        throw AssertionError("no '$t' message")
    }

    /** The next binary message, skipping text (pings); fails after [timeoutMs]. */
    fun awaitBinary(timeoutMs: Long = 5000): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (val m = read(500)) {
                is Msg.Binary -> return m.bytes
                is Msg.Close -> throw AssertionError("closed (${m.code}) while waiting for binary")
                else -> Unit
            }
        }
        throw AssertionError("no binary message")
    }

    override fun close() { runCatching { socket.close() } }
}

/** Waits until [cond] holds (polling), failing after [timeoutMs]. */
internal fun eventually(timeoutMs: Long = 5000, what: String = "condition", cond: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (cond()) return
        Thread.sleep(20)
    }
    throw AssertionError("timed out waiting for $what")
}
