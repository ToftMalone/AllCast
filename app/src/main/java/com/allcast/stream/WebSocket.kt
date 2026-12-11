package com.allcast.stream

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** One open WebSocket (RFC 6455), server side. Sends are thread-safe and block while the socket is full. */
interface WebSocket : Closeable {
    val remote: InetAddress
    val isOpen: Boolean

    /** Receives what the peer sends; set it in [WebSocketResource]'s `onOpen`. */
    var listener: Listener?

    @Throws(IOException::class)
    fun send(binary: ByteArray)

    @Throws(IOException::class)
    fun send(text: String)

    /** Sends a close frame with [code] and ends the connection. */
    fun close(code: Int)

    override fun close() = close(1000)

    interface Listener {
        fun onText(ws: WebSocket, text: String) {}
        fun onBinary(ws: WebSocket, data: ByteArray) {}
        /** The connection ended, cleanly ([code] from the peer's close frame) or not (1006). */
        fun onClose(ws: WebSocket, code: Int) {}
    }
}

/**
 * A WebSocket endpoint (the browser mode, a custom Cast receiver): answers the upgrade handshake, calls [onOpen] with
 * the socket, then reads the peer's frames on the connection's thread until it closes. A plain GET gets 426.
 */
class WebSocketResource(
    private val maxMessageBytes: Int = 1 shl 20,
    private val onOpen: (WebSocket) -> Unit,
) : HttpResource {
    override fun serve(exchange: HttpExchange) {
        val r = exchange.request
        val key = r.header("sec-websocket-key")
        val upgrade = r.header("upgrade")?.lowercase(Locale.ROOT)
        val connection = r.header("connection")?.lowercase(Locale.ROOT).orEmpty()
        if (r.method != "GET" || upgrade != "websocket" || "upgrade" !in connection || key == null) {
            exchange.send(426, mapOf("Upgrade" to "websocket"))
            return
        }
        if (r.header("sec-websocket-version") != "13") {
            exchange.send(400, mapOf("Sec-WebSocket-Version" to "13"))
            return
        }
        val (input, output) = exchange.upgrade(
            101,
            mapOf("Upgrade" to "websocket", "Connection" to "Upgrade", "Sec-WebSocket-Accept" to WebSockets.accept(key)),
        )
        val ws = ServerWebSocket(r.remote, input, output, maxMessageBytes)
        try {
            onOpen(ws)
            ws.readLoop()
        } finally {
            ws.closeQuietly()
        }
    }
}

object WebSockets {
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /** `Sec-WebSocket-Accept` for a client's `Sec-WebSocket-Key`. */
    fun accept(key: String): String {
        val sha = MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray(Charsets.ISO_8859_1))
        return Base64.getEncoder().encodeToString(sha)
    }

    const val OP_CONTINUATION = 0x0
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    /** A frame header for a payload of [length], unmasked (the server never masks). */
    fun header(opcode: Int, length: Long, fin: Boolean = true): ByteArray {
        val b0 = (if (fin) 0x80 else 0) or opcode
        return when {
            length < 126 -> byteArrayOf(b0.toByte(), length.toByte())
            length <= 0xFFFF -> byteArrayOf(b0.toByte(), 126, (length shr 8).toByte(), length.toByte())
            else -> ByteArray(10).also { h ->
                h[0] = b0.toByte(); h[1] = 127
                for (i in 0 until 8) h[2 + i] = (length shr (56 - 8 * i)).toByte()
            }
        }
    }
}

internal class ServerWebSocket(
    override val remote: InetAddress,
    private val input: InputStream,
    private val output: OutputStream,
    private val maxMessageBytes: Int,
) : WebSocket {
    @Volatile override var listener: WebSocket.Listener? = null
    @Volatile private var open = true
    private var closeNotified = false
    private val writeLock = Any()

    override val isOpen: Boolean get() = open

    override fun send(binary: ByteArray) = frame(WebSockets.OP_BINARY, binary)

    override fun send(text: String) = frame(WebSockets.OP_TEXT, text.toByteArray(Charsets.UTF_8))

    private fun frame(opcode: Int, payload: ByteArray) {
        if (!open) throw IOException("closed")
        synchronized(writeLock) {
            output.write(WebSockets.header(opcode, payload.size.toLong()))
            output.write(payload)
            output.flush()
        }
    }

    override fun close(code: Int) {
        if (!open) return
        runCatching {
            synchronized(writeLock) {
                output.write(WebSockets.header(WebSockets.OP_CLOSE, 2))
                output.write(byteArrayOf((code shr 8).toByte(), code.toByte()))
                output.flush()
            }
        }
        open = false
        runCatching { input.close() }
        runCatching { output.close() }
        notifyClose(code)
    }

    fun closeQuietly() {
        if (open) {
            open = false
            runCatching { output.close() }
        }
        notifyClose(1006)
    }

    private fun notifyClose(code: Int) {
        synchronized(this) {
            if (closeNotified) return
            closeNotified = true
        }
        listener?.onClose(this, code)
    }

    /** Reads frames until the peer closes or breaks the rules (RFC 6455 §5). */
    fun readLoop() {
        val message = ByteArrayOutputStream()
        var messageOp = -1
        try {
            while (open) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = readByte()
                val fin = b0 and 0x80 != 0
                val rsv = b0 and 0x70
                val opcode = b0 and 0x0F
                val masked = b1 and 0x80 != 0
                var len = (b1 and 0x7F).toLong()
                if (rsv != 0 || !masked) { close(1002); return }
                if (len == 126L) len = ((readByte() shl 8) or readByte()).toLong()
                else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or readByte().toLong() } }
                val control = opcode >= 0x8
                if (control && (len > 125 || !fin)) { close(1002); return }
                if (len > maxMessageBytes || message.size() + len > maxMessageBytes) { close(1009); return }
                val mask = ByteArray(4).also { readFully(it) }
                val payload = ByteArray(len.toInt()).also { readFully(it) }
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                when (opcode) {
                    WebSockets.OP_PING -> synchronized(writeLock) {
                        output.write(WebSockets.header(WebSockets.OP_PONG, payload.size.toLong()))
                        output.write(payload)
                        output.flush()
                    }
                    WebSockets.OP_PONG -> Unit
                    WebSockets.OP_CLOSE -> {
                        val code = if (payload.size >= 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else 1005
                        // Echo the close (RFC 6455 §5.5.1), then end.
                        runCatching {
                            synchronized(writeLock) {
                                output.write(WebSockets.header(WebSockets.OP_CLOSE, 2))
                                output.write(byteArrayOf((code shr 8).toByte(), code.toByte()))
                                output.flush()
                            }
                        }
                        open = false
                        notifyClose(code)
                        return
                    }
                    WebSockets.OP_TEXT, WebSockets.OP_BINARY, WebSockets.OP_CONTINUATION -> {
                        if (opcode == WebSockets.OP_CONTINUATION) {
                            if (messageOp < 0) { close(1002); return }
                        } else {
                            if (messageOp >= 0) { close(1002); return }
                            messageOp = opcode
                        }
                        message.write(payload)
                        if (fin) {
                            val data = message.toByteArray()
                            message.reset()
                            val op = messageOp
                            messageOp = -1
                            val l = listener
                            if (op == WebSockets.OP_TEXT) l?.onText(this, String(data, Charsets.UTF_8)) else l?.onBinary(this, data)
                        }
                    }
                    else -> { close(1002); return }
                }
            }
        } catch (e: IOException) {
            // The peer went away.
        }
        open = false
        notifyClose(1006)
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun readFully(buf: ByteArray) {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) throw EOFException()
            n += r
        }
    }
}
