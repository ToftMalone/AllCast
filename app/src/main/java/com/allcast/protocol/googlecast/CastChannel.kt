package com.allcast.protocol.googlecast

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The CASTV2 namespaces Allcast speaks. */
object Ns {
    const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
    /** Cast Streaming control (OFFER / ANSWER), Open Screen `kCastWebrtcNamespace`. */
    const val WEBRTC = "urn:x-cast:com.google.cast.webrtc"
    /** Device authentication (binary payloads, [DeviceAuth]). */
    const val DEVICEAUTH = DeviceAuth.NAMESPACE
}

/** A message read from the receiver, with its JSON when the payload is one. */
class Inbound(val message: CastMessage, val json: JsonObject?) {
    val namespace: String get() = message.namespace
    val source: String get() = message.sourceId
    val type: String? get() = json?.str("type")
    val requestId: Int? get() = json?.int("requestId")
    override fun toString() = message.toString()
}

/** The byte streams of one connection to a receiver (TLS in the app, plain sockets in tests). */
class CastStreams(
    val input: InputStream,
    val output: OutputStream,
    private val closer: Closeable,
    /** The SHA-256 of the receiver's TLS certificate (hex), null without TLS (tests). */
    val peerCertificate: String? = null,
    /** The DER of the receiver's TLS certificate, as it came in the handshake: what deviceauth signs. Null without TLS. */
    val peerCertificateDer: ByteArray? = null,
) : Closeable {
    override fun close() { runCatching { closer.close() } }
}

/**
 * One CASTV2 channel to a receiver: reads messages on its own thread, writes them under a lock, answers and sends
 * heartbeats, numbers requests and matches their replies.
 *
 * Heartbeat: a PING to `receiver-0` every [Timing.pingIntervalMs]; the receiver's own PINGs get a PONG. When nothing
 * has come from the receiver for [Timing.lostAfterMs], the link is lost (the device left the network, went to
 * sleep, or the socket died without a FIN).
 */
class CastChannel(
    private val streams: CastStreams,
    private val timing: Timing = Timing(),
    /** Monotonic milliseconds (JVM-safe: no android.os). */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    val senderId: String = "sender-0",
) {
    data class Timing(
        val pingIntervalMs: Long = 5_000,
        /** Silence after which the link is lost: two missed PONGs and some slack. */
        val lostAfterMs: Long = 12_000,
        val requestTimeoutMs: Long = 10_000,
    )

    sealed interface State {
        data object Open : State
        data class Lost(val reason: String) : State
        data object Closed : State
    }

    private val _state = MutableStateFlow<State>(State.Open)
    val state: StateFlow<State> = _state.asStateFlow()

    private val writeLock = Any()
    private val requestIds = AtomicInteger((1..1000).random())
    private val waiters = CopyOnWriteArrayList<Waiter>()
    private val listeners = CopyOnWriteArrayList<(Inbound) -> Unit>()
    private val closing = AtomicBoolean(false)
    @Volatile private var lastInboundMs = nowMs()
    private var reader: Thread? = null
    private var heart: Thread? = null

    private class Waiter(val predicate: (Inbound) -> Boolean, val result: CompletableDeferred<Inbound>)

    fun nextRequestId(): Int = requestIds.incrementAndGet()

    /** Every inbound message, on the reader thread (keep it short). */
    fun addListener(l: (Inbound) -> Unit) { listeners += l }

    fun removeListener(l: (Inbound) -> Unit) { listeners -= l }

    fun start() {
        lastInboundMs = nowMs()
        reader = Thread({ readLoop() }, "cast-read").apply { isDaemon = true; start() }
        heart = Thread({ heartLoop() }, "cast-heartbeat").apply { isDaemon = true; start() }
    }

    private fun readLoop() {
        try {
            while (!closing.get()) {
                val m = CastFraming.read(streams.input) ?: return fail("the receiver closed the connection")
                lastInboundMs = nowMs()
                val json = if (m.payloadUtf8 != null) parseJsonObject(m.payloadUtf8) else null
                val inbound = Inbound(m, json)
                if (m.namespace == Ns.HEARTBEAT && inbound.type == "PING") {
                    runCatching { sendNow(m.sourceId, Ns.HEARTBEAT, mapOf("type" to "PONG")) }
                    continue
                }
                for (w in waiters) {
                    if (runCatching { w.predicate(inbound) }.getOrDefault(false)) {
                        waiters.remove(w)
                        w.result.complete(inbound)
                    }
                }
                for (l in listeners) runCatching { l(inbound) }
            }
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun heartLoop() {
        var nextPing = nowMs()
        while (!closing.get() && _state.value == State.Open) {
            val now = nowMs()
            if (now - lastInboundMs > timing.lostAfterMs) return fail("no heartbeat for ${now - lastInboundMs} ms")
            if (now >= nextPing) {
                runCatching { sendNow(RECEIVER_0, Ns.HEARTBEAT, mapOf("type" to "PING")) }
                    .onFailure { return fail("ping failed: ${it.message}") }
                nextPing = now + timing.pingIntervalMs
            }
            try {
                Thread.sleep(minOf(250L, timing.pingIntervalMs, timing.lostAfterMs / 4).coerceAtLeast(10))
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun fail(reason: String) {
        if (closing.get()) return
        if (_state.compareAndSet(State.Open, State.Lost(reason))) {
            streams.close()
            waiters.forEach { it.result.cancel() }
            waiters.clear()
        }
    }

    /** Writes one message now, on the calling thread (blocking). */
    fun sendNow(destination: String, namespace: String, payload: JsonObject) {
        sendNow(CastMessage(senderId, destination, namespace, JsonOut.write(payload)))
    }

    /** Writes one message now, on the calling thread (blocking). */
    private fun sendNow(message: CastMessage) {
        val frame = CastFraming.frame(message)
        synchronized(writeLock) {
            streams.output.write(frame)
            streams.output.flush()
        }
    }

    /** Writes one message on the IO dispatcher; false when the link is down. */
    suspend fun send(destination: String, namespace: String, payload: JsonObject): Boolean =
        send(CastMessage(senderId, destination, namespace, JsonOut.write(payload)))

    private suspend fun send(message: CastMessage): Boolean =
        withContext(Dispatchers.IO) {
            if (_state.value != State.Open) return@withContext false
            runCatching { sendNow(message) }.onFailure { fail("write failed: ${it.message}") }.isSuccess
        }

    /**
     * Registers [predicate] before sending, then waits for the first inbound message it accepts. Null on timeout or
     * when the link goes down.
     */
    suspend fun exchange(
        destination: String,
        namespace: String,
        payload: JsonObject,
        timeoutMs: Long = timing.requestTimeoutMs,
        predicate: (Inbound) -> Boolean,
    ): Reply = exchange(CastMessage(senderId, destination, namespace, JsonOut.write(payload)), timeoutMs, predicate)

    /** As [exchange], with a binary payload (deviceauth). */
    suspend fun exchangeBinary(
        destination: String,
        namespace: String,
        payload: ByteArray,
        timeoutMs: Long = timing.requestTimeoutMs,
        predicate: (Inbound) -> Boolean,
    ): Reply = exchange(CastMessage(senderId, destination, namespace, payloadBinary = payload), timeoutMs, predicate)

    private suspend fun exchange(message: CastMessage, timeoutMs: Long, predicate: (Inbound) -> Boolean): Reply {
        val w = Waiter(predicate, CompletableDeferred())
        waiters += w
        try {
            if (!send(message)) return Reply.Down
            val r = withTimeoutOrNull(timeoutMs) { runCatching { w.result.await() }.getOrNull() }
            return when {
                r != null -> Reply.Got(r)
                _state.value != State.Open -> Reply.Down
                else -> Reply.TimedOut
            }
        } finally {
            waiters.remove(w)
        }
    }

    /** Sends [payload] with a fresh `requestId` and waits for the message that carries the same id. */
    suspend fun request(
        destination: String,
        namespace: String,
        payload: JsonObject,
        timeoutMs: Long = timing.requestTimeoutMs,
    ): Reply {
        val id = nextRequestId()
        return exchange(destination, namespace, payload + ("requestId" to id), timeoutMs) { it.requestId == id }
    }

    sealed interface Reply {
        data class Got(val inbound: Inbound) : Reply
        data object TimedOut : Reply
        data object Down : Reply
    }

    /** Closes the socket for good (idempotent); [state] becomes Closed unless it was already lost. */
    fun close() {
        if (!closing.compareAndSet(false, true)) return
        _state.compareAndSet(State.Open, State.Closed)
        streams.close()
        heart?.interrupt()
        waiters.forEach { it.result.cancel() }
        waiters.clear()
    }

    companion object {
        const val RECEIVER_0 = "receiver-0"
    }
}
