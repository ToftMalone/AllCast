package com.allcast.protocol.googlecast

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * TLS as receivers do it: a self-signed certificate made at test time with the JDK's keytool (skipped when the JDK
 * has none). The client accepts it, pins it for the connection, and speaks CASTV2 over it.
 */
class CastTlsTest {
    private val dir: File = Files.createTempDirectory("cast-tls").toFile().apply { deleteOnExit() }

    private fun keystore(name: String): KeyStore? {
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        if (!keytool.canExecute()) return null
        val f = File(dir, "$name.p12")
        val p = ProcessBuilder(
            keytool.path, "-genkeypair", "-alias", "cast", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$name", "-validity", "2", "-storetype", "PKCS12",
            "-keystore", f.path, "-storepass", "changeit", "-keypass", "changeit",
        ).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        if (p.waitFor() != 0) return null
        return KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "changeit".toCharArray()) } }
    }

    @Test fun acceptsASelfSignedReceiverAndSpeaksCastv2() {
        val ks = keystore("receiver")
        assumeTrue("keytool unavailable", ks != null)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "changeit".toCharArray()) }
        // A Robolectric test run earlier in this JVM installs Conscrypt as the first provider, and its server side cannot
        // run on a desktop JVM's module system (nor can the JDK's own once Conscrypt is first): the test needs a JVM
        // that only has the JDK's TLS. testDebugJvmTest is that JVM (app/build.gradle.kts, plainJvmTests): there,
        // Conscrypt means a Robolectric test slipped in, and the test fails rather than skips.
        val provider = SSLContext.getDefault().provider.name
        if (System.getProperty("allcast.jvmTests") == "true") {
            assertEquals("a Robolectric test ran in testDebugJvmTest and installed Conscrypt", "SunJSSE", provider)
        }
        assumeTrue("Conscrypt installed by Robolectric", provider == "SunJSSE")
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val server = ctx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket
        val fake = FakeCastReceiver()
        Thread({
            val s = runCatching { server.accept() }.getOrNull() ?: return@Thread
            fake.serve(s.getInputStream(), s.getOutputStream())
        }, "tls-receiver").apply { isDaemon = true; start() }
        try {
            val streams = CastTls.open("127.0.0.1", server.localPort)
            val channel = CastChannel(streams)
            channel.start()
            val reply = runBlocking { channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "GET_STATUS")) }
            assertTrue("$reply ${channel.state.value}", reply is CastChannel.Reply.Got)
            assertEquals("RECEIVER_STATUS", (reply as CastChannel.Reply.Got).inbound.type)
            channel.close()
            assertSame(CastChannel.State.Closed, channel.state.value)
        } finally {
            server.close()
            fake.close()
        }
    }

    @Test fun pinsTheFirstCertificateOfTheConnection() {
        val a = keystore("a")
        val b = keystore("b")
        assumeTrue("keytool unavailable", a != null && b != null)
        val certA = a!!.getCertificate("cast") as X509Certificate
        val certB = b!!.getCertificate("cast") as X509Certificate
        val tm = CastTls.PinnedForConnection()
        tm.checkServerTrusted(arrayOf(certA), "EC")
        tm.checkServerTrusted(arrayOf(certA), "EC") // A renegotiation with the same certificate.
        try {
            tm.checkServerTrusted(arrayOf(certB), "EC")
            throw AssertionError("a second certificate was accepted")
        } catch (_: CertificateException) {
        }
        try {
            tm.checkServerTrusted(arrayOf(), "EC")
            throw AssertionError("an empty chain was accepted")
        } catch (_: CertificateException) {
        }
        // A fresh connection pins afresh: nothing is remembered.
        CastTls.PinnedForConnection().checkServerTrusted(arrayOf(certB), "EC")
    }

    /** AND-1: a reconnection of the cast expects the certificate its first connection met, and only that one. */
    @Test fun aReconnectionRefusesAnotherCertificate() {
        val a = keystore("a")
        val b = keystore("b")
        assumeTrue("keytool unavailable", a != null && b != null)
        val certA = a!!.getCertificate("cast") as X509Certificate
        val certB = b!!.getCertificate("cast") as X509Certificate
        val tm = CastTls.PinnedForConnection(expected = CastTls.fingerprint(certA))
        tm.checkServerTrusted(arrayOf(certA), "EC")
        val other = CastTls.PinnedForConnection(expected = CastTls.fingerprint(certA))
        try {
            other.checkServerTrusted(arrayOf(certB), "EC")
            throw AssertionError("another certificate was accepted")
        } catch (_: CertificateException) {
        }
        assertTrue(other.mismatch)
        assertEquals(64, CastTls.fingerprint(certA).length)
        assertTrue(CastTls.fingerprint(certA) != CastTls.fingerprint(certB))
    }

    /** Over real TLS: the first connection reports the certificate's hash, a reconnection with another fails as such. */
    @Test fun openReportsTheCertificateAndRefusesAnotherOnReconnection() {
        val ks = keystore("receiver")
        assumeTrue("keytool unavailable", ks != null)
        assumeTrue("Conscrypt installed by Robolectric", SSLContext.getDefault().provider.name == "SunJSSE")
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "changeit".toCharArray()) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val server = ctx.serverSocketFactory.createServerSocket(0, 4, InetAddress.getLoopbackAddress()) as SSLServerSocket
        Thread({
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: return@Thread
                Thread({ runCatching { (s as javax.net.ssl.SSLSocket).startHandshake(); s.getInputStream().read() }; runCatching { s.close() } }).apply { isDaemon = true; start() }
            }
        }, "tls-receiver").apply { isDaemon = true; start() }
        try {
            val cert = CastTls.fingerprint(ks!!.getCertificate("cast") as X509Certificate)
            val first = CastTls.open("127.0.0.1", server.localPort)
            assertEquals(cert, first.peerCertificate)
            // The DER deviceauth signs: the server's certificate, byte for byte.
            assertTrue(ks.getCertificate("cast").encoded.contentEquals(first.peerCertificateDer))
            first.close()
            CastTls.open("127.0.0.1", server.localPort, expected = cert).close()
            val wrong = "00".repeat(32)
            try {
                CastTls.open("127.0.0.1", server.localPort, expected = wrong).close()
                throw AssertionError("another certificate was accepted on a reconnection")
            } catch (e: CastTls.ReceiverChangedException) {
                assertTrue(CastTls.error(e) is com.allcast.cast.CastError.ReceiverChanged)
            }
        } finally {
            server.close()
        }
    }
}
