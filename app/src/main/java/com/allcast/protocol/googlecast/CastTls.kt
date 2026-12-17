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
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TLS to a Cast receiver (port 8009). Receivers present a self-signed, per-device certificate that no CA vouches for:
 * the TLS handshake itself accepts the cast's first certificate, so the link is encrypted, and Google Cast's device
 * authentication ([DeviceAuth], the deviceauth challenge GoogleCastProtocol sends right after TLS) is what checks that
 * a genuine Google Cast device holds it (docs/research/google-cast.md §5.1). The certificate is pinned for that
 * connection, and the cast's reconnections are opened with it ([open]'s `expected`): a different certificate then is
 * refused ([ReceiverChangedException]). Nothing is kept beyond the cast: Allcast remembers no device.
 */
object CastTls {
    const val CONNECT_TIMEOUT_MS = 5_000
    const val HANDSHAKE_TIMEOUT_MS = 8_000

    /** Another certificate than the one the cast's first connection met: another device answers in the TV's place. */
    class ReceiverChangedException(detail: String) : IOException(detail)

    /**
     * Accepts the receiver's first certificate and only that one afterwards. [expected]: the SHA-256 (hex) the
     * certificate must have (a reconnection of the cast); null, any first one. Never trusts a client.
     */
    class PinnedForConnection(private val expected: String? = null) : X509TrustManager {
        @Volatile var pinned: X509Certificate? = null
            private set

        /** A certificate was refused because it is not the [expected] one. */
        @Volatile var mismatch = false
            private set

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("the receiver sent no certificate")
            synchronized(this) {
                val p = pinned
                if (p == null) {
                    if (expected != null && !expected.equals(fingerprint(leaf), ignoreCase = true)) {
                        mismatch = true
                        throw CertificateException("not the certificate of the cast's first connection")
                    }
                    pinned = leaf
                } else if (!p.encoded.contentEquals(leaf.encoded)) throw CertificateException("the receiver's certificate changed")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("no client is trusted")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** The SHA-256 of [cert]'s DER encoding, lowercase hex. */
    fun fingerprint(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

    /**
     * Opens the TLS socket (blocking: call it off the main thread), through [network] when given (the Wi-Fi that
     * reaches the receiver, even when the phone's default network is mobile data). [expected]: the certificate's
     * SHA-256 the receiver must present (a reconnection), else [ReceiverChangedException].
     */
    fun open(host: String, port: Int, network: CastNetwork? = null, expected: String? = null): CastStreams {
        val tm = PinnedForConnection(expected)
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
            // The DER as it came in the handshake (Android and the JDK keep the original encoding): deviceauth signs it.
            return CastStreams(tls.inputStream, tls.outputStream, tls, tm.pinned?.let(::fingerprint), tm.pinned?.encoded)
        } catch (e: Exception) {
            runCatching { socket?.close() }
            runCatching { plain.close() }
            if (tm.mismatch) throw ReceiverChangedException("TLS: ${e.message}")
            throw e
        }
    }

    /** What a failure to open the connection means for the user. */
    fun error(e: Throwable): CastError = when {
        e is ReceiverChangedException -> CastError.ReceiverChanged(e.message)
        e is SocketException && e.message.orEmpty().let { "EACCES" in it || "EPERM" in it || "ermission denied" in it } ->
            CastError.LocalNetworkDenied
        e is ConnectException || e is NoRouteToHostException || e is SocketTimeoutException || e is UnknownHostException ->
            CastError.Unreachable(e.message)
        e is SSLException -> CastError.Failed("TLS: ${e.message}")
        e is IOException -> CastError.Unreachable(e.message)
        else -> CastError.Failed(e.message ?: e.javaClass.simpleName)
    }
}
