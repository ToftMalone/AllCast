package com.allcast.protocol.googlecast

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Test certificates, written in DER by hand: keytool cannot make certificate policies, unknown critical extensions or
 * a certificate without key usage. Test keys made here (never Google's): a test root stands for the Cast roots.
 */
object TestCerts {
    const val DAY = 24L * 3600 * 1000
    const val YEAR = 365 * DAY

    /** Bit numbers of KeyUsage. */
    const val DIGITAL_SIGNATURE = 0
    const val KEY_CERT_SIGN = 5
    const val CRL_SIGN = 6

    const val AUDIO_ONLY = "1.3.6.1.4.1.11129.2.5.2"

    class Made(val cert: X509Certificate, val keys: KeyPair) {
        val der: ByteArray get() = cert.encoded
    }

    private val keyCache = ConcurrentHashMap<String, KeyPair>()

    /** An RSA key of [bits], the same for the same [name] within the test run (keys are slow to make). */
    fun keys(name: String, bits: Int = 2048): KeyPair = keyCache.getOrPut("$name/$bits") {
        KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
    }

    /**
     * A certificate for [cn], issued by [issuer] (null: self-signed), valid from [notBefore] to [notAfter] (ms).
     * [ca]: a basic constraints extension (true: CA, false: not a CA, null: none); [keyUsage]: the KeyUsage bits (null:
     * none).
     */
    fun make(
        cn: String,
        issuer: Made? = null,
        notBefore: Long,
        notAfter: Long,
        ca: Boolean? = null,
        pathLen: Int? = null,
        keyUsage: Set<Int>? = null,
        policies: List<String> = emptyList(),
        unknownCritical: Boolean = false,
        nameConstraints: Boolean = false,
        hash: String = "SHA256",
        keys: KeyPair = keys(cn),
        serial: Long = cn.hashCode().toLong() and 0x7fffffff,
    ): Made {
        val alg = algId(hash)
        val exts = ArrayList<ByteArray>()
        if (ca != null) {
            val bc = if (ca) seq(byteArrayOf(0x01, 0x01, 0xFF.toByte()), pathLen?.let { integer(BigInteger.valueOf(it.toLong())) } ?: ByteArray(0)) else seq()
            exts += extension("2.5.29.19", true, bc)
        }
        if (keyUsage != null) exts += extension("2.5.29.15", true, bitString(keyUsage))
        if (policies.isNotEmpty()) exts += extension("2.5.29.32", false, seq(*policies.map { seq(oid(it)) }.toTypedArray()))
        if (nameConstraints) {
            // permittedSubtrees: dNSName example.com
            val subtree = seq(tlv(0x82, "example.com".toByteArray()))
            exts += extension("2.5.29.30", true, seq(tlv(0xA0, subtree)))
        }
        if (unknownCritical) exts += extension("1.3.6.1.4.1.99999.1", true, tlv(0x04, byteArrayOf(1)))
        val subject = name(cn)
        val tbs = seq(
            tlv(0xA0, integer(BigInteger.valueOf(2))),
            integer(BigInteger.valueOf(serial)),
            alg,
            issuer?.let { name(DeviceAuth.commonName(it.cert.subjectX500Principal)) } ?: subject,
            seq(time(notBefore), time(notAfter)),
            subject,
            keys.public.encoded,
            if (exts.isEmpty()) ByteArray(0) else tlv(0xA3, seq(*exts.toTypedArray())),
        )
        val signer = issuer?.keys ?: keys
        val sig = Signature.getInstance("${hash}withRSA").run {
            initSign(signer.private)
            update(tbs)
            sign()
        }
        val der = seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        return Made(cert, keys)
    }

    /** What a receiver signs: [nonce] then the TLS certificate's DER, with [hash]withRSA by [keys]. */
    fun sign(keys: KeyPair, nonce: ByteArray?, tlsDer: ByteArray, hash: String = "SHA256"): ByteArray =
        Signature.getInstance("${hash}withRSA").run {
            initSign(keys.private)
            nonce?.let { update(it) }
            update(tlsDer)
            sign()
        }

    // DER.

    fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = body.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n ushr 8); out.write(n and 0xFF) }
            else -> { out.write(0x83); out.write(n ushr 16); out.write((n ushr 8) and 0xFF); out.write(n and 0xFF) }
        }
        out.write(body)
        return out.toByteArray()
    }

    fun seq(vararg parts: ByteArray): ByteArray = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })

    private fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())

    fun oid(dotted: String): ByteArray {
        val p = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((p[0] * 40 + p[1]).toInt())
        for (v in p.drop(2)) {
            val bytes = ArrayList<Int>()
            var x = v
            bytes += (x and 0x7F).toInt()
            x = x ushr 7
            while (x > 0) { bytes += ((x and 0x7F) or 0x80).toInt(); x = x ushr 7 }
            bytes.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun algId(hash: String): ByteArray = seq(
        oid(if (hash == "SHA1") "1.2.840.113549.1.1.5" else "1.2.840.113549.1.1.11"),
        byteArrayOf(0x05, 0x00),
    )

    private fun name(cn: String): ByteArray = seq(tlv(0x31, seq(oid("2.5.4.3"), tlv(0x0C, cn.toByteArray()))))

    private fun time(ms: Long): ByteArray {
        val year = SimpleDateFormat("yyyy", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms)).toInt()
        val utc = year in 1950..2049
        val f = SimpleDateFormat(if (utc) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(if (utc) 0x17 else 0x18, f.format(Date(ms)).toByteArray())
    }

    private fun extension(oid: String, critical: Boolean, value: ByteArray): ByteArray =
        if (critical) seq(oid(oid), byteArrayOf(0x01, 0x01, 0xFF.toByte()), tlv(0x04, value)) else seq(oid(oid), tlv(0x04, value))

    private fun bitString(bits: Set<Int>): ByteArray {
        val max = bits.maxOrNull() ?: 0
        val n = max / 8 + 1
        val bytes = ByteArray(n)
        for (b in bits) bytes[b / 8] = (bytes[b / 8].toInt() or (0x80 ushr (b % 8))).toByte()
        val unused = 7 - (max % 8)
        return tlv(0x03, byteArrayOf(unused.toByte()) + bytes)
    }

    /**
     * A Cast-like world: a test root, an intermediate, a device certificate (2 years) and a receiver's TLS certificate
     * (2 days), all valid at [now].
     */
    class Chain(
        val now: Long = System.currentTimeMillis(),
        rootValid: LongRange = now - 5 * YEAR..now + 10 * YEAR,
        icaValid: LongRange = now - YEAR..now + 5 * YEAR,
        leafValid: LongRange = now - DAY..now + 2 * YEAR,
        tlsValid: LongRange = now - 3_600_000..now + 2 * DAY,
        leafKeyUsage: Set<Int>? = setOf(DIGITAL_SIGNATURE),
        leafBits: Int = 2048,
        icaCa: Boolean? = true,
        icaPolicies: List<String> = emptyList(),
        icaUnknownCritical: Boolean = false,
        icaNameConstraints: Boolean = false,
        rootName: String = "Test Cast Root",
    ) {
        val root = make(rootName, null, rootValid.first, rootValid.last, ca = true, pathLen = 2, keyUsage = setOf(KEY_CERT_SIGN, CRL_SIGN), hash = "SHA1")
        val ica = make(
            "Test Cast ICA", root, icaValid.first, icaValid.last, ca = icaCa, keyUsage = setOf(KEY_CERT_SIGN),
            policies = icaPolicies, unknownCritical = icaUnknownCritical, nameConstraints = icaNameConstraints,
        )
        val leaf = make(
            "Test Device 1234", ica, leafValid.first, leafValid.last, keyUsage = leafKeyUsage,
            keys = keys("Test Device 1234", leafBits),
        )
        val tls = make("Test TLS", null, tlsValid.first, tlsValid.last, keys = keys("Test TLS"))
        val roots: List<X509Certificate> get() = listOf(root.cert)

        /** The receiver's answer to [nonce]: signed by the device key over [nonce] and [signedTls]. */
        fun response(
            nonce: ByteArray?,
            hash: Int? = DeviceAuth.HASH_SHA256,
            signedTls: ByteArray = tls.der,
            signer: KeyPair = leaf.keys,
            signedNonce: ByteArray? = nonce,
        ) = DeviceAuth.Response(
            signature = sign(signer, signedNonce, signedTls, if (hash == DeviceAuth.HASH_SHA256) "SHA256" else "SHA1"),
            clientAuthCertificate = leaf.der,
            intermediateCertificates = listOf(ica.der),
            signatureAlgorithm = DeviceAuth.SIG_RSASSA_PKCS1V15,
            senderNonce = nonce,
            hashAlgorithm = hash,
        )
    }
}
