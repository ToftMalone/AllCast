package com.allcast.protocol.googlecast

import com.allcast.cast.CastError
import com.allcast.cast.CastNetwork
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TLS to a Cast receiver (port 8009). Receivers present a self-signed, per-device certificate that no CA vouches for
 * (the Cast way to authenticate a device is the deviceauth namespace, which the Default Media Receiver and the
 * mirroring receiver do not require of a sender, docs/research/google-cast.md §5.1). So the certificate is accepted,
 * and pinned for the life of this one connection only: a different certificate inside it is refused. Nothing is
 * kept: Allcast remembers no device.
 */
object CastTls {
    const val CONNECT_TIMEOUT_MS = 5_000
    const val HANDSHAKE_TIMEOUT_MS = 8_000

    /** Accepts the receiver's first certificate and only that one afterwards. Never trusts a client. */
    class PinnedForConnection : X509TrustManager {
        @Volatile var pinned: X509Certificate? = null
            private set

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("the receiver sent no certificate")
            synchronized(this) {
                val p = pinned
                if (p == null) pinned = leaf
                else if (!p.encoded.contentEquals(leaf.encoded)) throw CertificateException("the receiver's certificate changed")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("no client is trusted")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /**
     * Opens the TLS socket (blocking: call it off the main thread), through [network] when given (the Wi-Fi that
     * reaches the receiver, even when the phone's default network is mobile data).
     */
    fun open(host: String, port: Int, network: CastNetwork? = null): CastStreams {
        val tm = PinnedForConnection()
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), null)
        val plain = network?.tcp() ?: Socket()
        var socket: SSLSocket? = null
        try {
            plain.tcpNoDelay = true
            plain.keepAlive = true
            plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            // TLS over the connected socket (closing it closes both).
            val tls = ctx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            socket = tls
            tls.soTimeout = HANDSHAKE_TIMEOUT_MS
            tls.startHandshake()
            tls.soTimeout = 0 // The heartbeat watches the link from here.
            return CastStreams(tls.inputStream, tls.outputStream, tls)
        } catch (e: Exception) {
            runCatching { socket?.close() }
            runCatching { plain.close() }
            throw e
        }
    }

    /** What a failure to open the connection means for the user. */
    fun error(e: Throwable): CastError = when {
        e is SocketException && e.message.orEmpty().let { "EACCES" in it || "EPERM" in it || "ermission denied" in it } ->
            CastError.LocalNetworkDenied
        e is ConnectException || e is NoRouteToHostException || e is SocketTimeoutException || e is UnknownHostException ->
            CastError.Unreachable(e.message)
        e is SSLException -> CastError.Failed("TLS: ${e.message}")
        e is IOException -> CastError.Unreachable(e.message)
        else -> CastError.Failed(e.message ?: e.javaClass.simpleName)
    }
}
