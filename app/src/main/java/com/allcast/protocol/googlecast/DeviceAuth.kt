package com.allcast.protocol.googlecast

import com.allcast.cast.CastError
import java.io.ByteArrayOutputStream
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Google Cast device authentication (the `urn:x-cast:com.google.cast.tp.deviceauth` namespace), as Chrome does it on
 * every channel right after TLS (Chromium `cast_socket.cc`, `cast_auth_util.cc`; Open Screen
 * `cast/sender/channel/cast_auth_util.cc`, `cast/common/certificate/boringssl_trust_store.cc`, `cast_cert_validator.cc`):
 *
 * 1. Allcast sends `DeviceAuthMessage{challenge{sender_nonce = 16 fresh random bytes, hash_algorithm = SHA256}}`.
 * 2. The receiver answers with its device certificate (`client_auth_certificate`), its intermediates and a signature,
 *    by that certificate's key, over `sender_nonce || DER of the receiver's TLS certificate of this connection`.
 * 3. [verify] checks the chain up to a Google Cast root ([CastRoots]), the signature, the nonce, and the TLS
 *    certificate's dates (at most [MAX_TLS_LIFETIME_DAYS] days left, as Chrome).
 *
 * This proves that the receiver holds the key of a genuine Google Cast device certificate and that the TLS link ends
 * at that device; not that it is the user's own TV. What the verdict leads to is [policy]'s: see [ENFORCE].
 *
 * Known limit, [ENFORCE] or not: this is no protection against an impostor. Only a receiver that answers the challenge
 * wrongly ([Verdict.Forged]) can be refused. One that never answers (5 s), answers an `AuthError`, or closes the
 * connection after the challenge is [Verdict.Unverified]: on a first connection the cast goes on (after a close, on a
 * connection reopened with no challenge at all), so an impostor passes by simply not answering. Only a reconnection
 * after signs of a restart (a device key expected) holds back on Unverified: that attempt fails and the next one
 * challenges again (see [policy]). Hence the UI says « encrypted », never
 * « authenticated », and release notes must never call this authentication or protection (docs/research/google-cast.md
 * §5.1).
 */
object DeviceAuth {
    const val NAMESPACE = "urn:x-cast:com.google.cast.tp.deviceauth"

    /**
     * Whether a definite failure refuses the receiver ([CastError.NotAuthentic], or [CastError.ReceiverChanged] on a
     * reconnection after a restart whose device key differs). On: the Freebox Player Pop (Shenzhen SEI Robotics, Amlogic
     * S905X2) answered « deviceauth ok » on every connection with v0.8, chained up to Cast Root CA. Only a definite
     * failure refuses ([policy]): no answer or an AuthError still goes on, and says so in the journal (on a reconnection
     * after a restart, it is retried instead). Off, every refusal
     * would only be written (« deviceauth WOULD REFUSE »).
     */
    const val ENFORCE = true

    const val NONCE_SIZE = 16
    /** Chromium/Open Screen `kMaxSelfSignedCertLifetimeInDays`. */
    const val MAX_TLS_LIFETIME_DAYS = 4
    const val MIN_RSA_BITS = 2048

    // Proto enums (cast_channel.proto).
    const val SIG_UNSPECIFIED = 0
    const val SIG_RSASSA_PKCS1V15 = 1
    const val SIG_RSASSA_PSS = 2
    const val HASH_SHA1 = 0
    const val HASH_SHA256 = 1
    const val ERR_INTERNAL = 0
    const val ERR_NO_TLS = 1
    const val ERR_SIGNATURE_ALGORITHM_UNAVAILABLE = 2

    // --- Wire format: cast_channel.proto's DeviceAuthMessage, encoded by hand with Proto. ---

    class Challenge(
        val senderNonce: ByteArray?,
        /** Absent: SHA1 (the proto's default). */
        val hashAlgorithm: Int? = HASH_SHA256,
        /** Absent: RSASSA_PKCS1v15. */
        val signatureAlgorithm: Int? = null,
    )

    class Response(
        val signature: ByteArray,
        val clientAuthCertificate: ByteArray,
        val intermediateCertificates: List<ByteArray> = emptyList(),
        /** Absent: RSASSA_PKCS1v15. Ignored when verifying, as Chrome and Open Screen do (always PKCS#1 v1.5). */
        val signatureAlgorithm: Int? = null,
        /** Absent or empty: the receiver did not echo the nonce (Chrome accepts it). */
        val senderNonce: ByteArray? = null,
        /** Absent: SHA1 (the proto's default). */
        val hashAlgorithm: Int? = null,
        val crl: ByteArray? = null,
    ) {
        val hash: Int get() = hashAlgorithm ?: HASH_SHA1
    }

    class Message(val challenge: Challenge? = null, val response: Response? = null, val errorType: Int? = null)

    /** The challenge Allcast sends: Chrome's (`CreateAuthChallengeMessage`), its nonce fresh for each connection. */
    fun challenge(nonce: ByteArray): ByteArray = encode(Message(challenge = Challenge(nonce, HASH_SHA256)))

    fun encode(m: Message): ByteArray {
        val out = ByteArrayOutputStream()
        m.challenge?.let { c ->
            val b = ByteArrayOutputStream()
            c.signatureAlgorithm?.let { Proto.varintField(b, 1, it.toLong()) }
            c.senderNonce?.let { Proto.bytesField(b, 2, it) }
            c.hashAlgorithm?.let { Proto.varintField(b, 3, it.toLong()) }
            Proto.bytesField(out, 1, b.toByteArray())
        }
        m.response?.let { r ->
            val b = ByteArrayOutputStream()
            Proto.bytesField(b, 1, r.signature)
            Proto.bytesField(b, 2, r.clientAuthCertificate)
            r.intermediateCertificates.forEach { Proto.bytesField(b, 3, it) }
            r.signatureAlgorithm?.let { Proto.varintField(b, 4, it.toLong()) }
            r.senderNonce?.let { Proto.bytesField(b, 5, it) }
            r.hashAlgorithm?.let { Proto.varintField(b, 6, it.toLong()) }
            r.crl?.let { Proto.bytesField(b, 7, it) }
            Proto.bytesField(out, 2, b.toByteArray())
        }
        m.errorType?.let { e ->
            val b = ByteArrayOutputStream()
            Proto.varintField(b, 1, e.toLong())
            Proto.bytesField(out, 3, b.toByteArray())
        }
        return out.toByteArray()
    }

    /** Reads a DeviceAuthMessage; throws [CastWireException] when it is not one (a required field missing). */
    fun decode(bytes: ByteArray): Message {
        val r = Proto.Reader(bytes)
        var challenge: Challenge? = null
        var response: Response? = null
        var error: Int? = null
        while (!r.atEnd) {
            val key = r.varint()
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            when {
                field == 1 && wire == 2 -> challenge = decodeChallenge(r.bytes())
                field == 2 && wire == 2 -> response = decodeResponse(r.bytes())
                field == 3 && wire == 2 -> error = decodeError(r.bytes())
                else -> r.skip(wire)
            }
        }
        return Message(challenge, response, error)
    }

    private fun decodeChallenge(bytes: ByteArray): Challenge {
        val r = Proto.Reader(bytes)
        var sig: Int? = null
        var nonce: ByteArray? = null
        var hash: Int? = null
        while (!r.atEnd) {
            val key = r.varint()
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            when {
                field == 1 && wire == 0 -> sig = r.varint().toInt()
                field == 2 && wire == 2 -> nonce = r.bytes()
                field == 3 && wire == 0 -> hash = r.varint().toInt()
                else -> r.skip(wire)
            }
        }
        return Challenge(nonce, hash, sig)
    }

    private fun decodeResponse(bytes: ByteArray): Response {
        val r = Proto.Reader(bytes)
        var signature: ByteArray? = null
        var cert: ByteArray? = null
        val intermediates = ArrayList<ByteArray>()
        var sig: Int? = null
        var nonce: ByteArray? = null
        var hash: Int? = null
        var crl: ByteArray? = null
        while (!r.atEnd) {
            val key = r.varint()
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            when {
                field == 1 && wire == 2 -> signature = r.bytes()
                field == 2 && wire == 2 -> cert = r.bytes()
                field == 3 && wire == 2 -> intermediates += r.bytes()
                field == 4 && wire == 0 -> sig = r.varint().toInt()
                field == 5 && wire == 2 -> nonce = r.bytes()
                field == 6 && wire == 0 -> hash = r.varint().toInt()
                field == 7 && wire == 2 -> crl = r.bytes()
                else -> r.skip(wire)
            }
        }
        if (signature == null || cert == null) throw CastWireException("AuthResponse misses a required field")
        return Response(signature, cert, intermediates, sig, nonce, hash, crl)
    }

    private fun decodeError(bytes: ByteArray): Int {
        val r = Proto.Reader(bytes)
        var type: Int? = null
        while (!r.atEnd) {
            val key = r.varint()
            if ((key ushr 3).toInt() == 1 && (key and 7).toInt() == 0) type = r.varint().toInt() else r.skip((key and 7).toInt())
        }
        return type ?: throw CastWireException("AuthError misses its error_type")
    }

    fun errorName(type: Int): String = when (type) {
        ERR_INTERNAL -> "INTERNAL_ERROR"
        ERR_NO_TLS -> "NO_TLS"
        ERR_SIGNATURE_ALGORITHM_UNAVAILABLE -> "SIGNATURE_ALGORITHM_UNAVAILABLE"
        else -> "error $type"
    }

    // --- Verdicts. ---

    sealed interface Verdict {
        /** The receiver proved it holds a genuine Google Cast device key, bound to this TLS connection. */
        data class Ok(
            /** SHA-256 (hex) of the device certificate's public key (SPKI): the device's identity for this cast. */
            val deviceKey: String,
            /** The chain's common names, device certificate first, the root last. */
            val chain: List<String>,
            /** SHA1 or SHA256: what the receiver signed with. */
            val hash: String,
            val nonceEchoed: Boolean,
            /** The chain carries the audio-only Cast policy (a speaker: Chrome sends it no video). */
            val audioOnly: Boolean,
            /** Validated at the long-term grace date (an old device whose certificates expired), not now. */
            val graced: Boolean,
        ) : Verdict

        /** The receiver answered, and its answer is positively wrong: it is not what it claims. */
        data class Forged(val reason: String) : Verdict

        /**
         * Nothing could be proved either way (no answer, an AuthError, an answer that is not one, dates only).
         * [clock]: a date check failed, which a wrong phone clock also explains. [closed]: the receiver closed the
         * connection after the challenge.
         */
        data class Unverified(val reason: String, val clock: Boolean = false, val closed: Boolean = false) : Verdict

        /** No TLS certificate to bind to (a test's plain socket): no challenge is sent. */
        data object Skipped : Verdict
    }

    /** The verdict on the receiver's reply [m] to a challenge with [nonce], on a link whose TLS certificate is [tlsDer]. */
    fun check(m: CastMessage, tlsDer: ByteArray, nonce: ByteArray, nowMs: Long, roots: List<X509Certificate> = CastRoots.ALL): Verdict {
        val bytes = m.payloadBinary ?: return Verdict.Unverified("the reply is not binary")
        val msg = try {
            decode(bytes)
        } catch (e: CastWireException) {
            return Verdict.Unverified("the reply does not parse: ${e.message}")
        }
        msg.errorType?.let { return Verdict.Unverified("AuthError ${errorName(it)}") }
        val response = msg.response ?: return Verdict.Unverified("the reply has no response")
        return verify(response, tlsDer, nonce, nowMs, roots)
    }

    /**
     * Checks [response] for a challenge with [nonce] on a TLS link whose receiver certificate is [tlsDer], at [nowMs]
     * (wall clock), against [roots]. In Open Screen's order: the TLS certificate's dates, the nonce, the chain, the
     * hash, the signature.
     */
    fun verify(response: Response, tlsDer: ByteArray, nonce: ByteArray, nowMs: Long, roots: List<X509Certificate> = CastRoots.ALL): Verdict {
        val now = Date(nowMs)
        val tls = parse(tlsDer) ?: return Verdict.Unverified("the TLS certificate does not parse")
        if (now.before(tls.notBefore)) return Verdict.Unverified("the TLS certificate is not valid yet (from ${tls.notBefore.toInstant()})", clock = true)
        if (now.after(tls.notAfter)) return Verdict.Unverified("the TLS certificate expired (${tls.notAfter.toInstant()})", clock = true)
        if (tls.notAfter.time > nowMs + MAX_TLS_LIFETIME_DAYS * DAY_MS) {
            return Verdict.Forged("the TLS certificate is valid for more than $MAX_TLS_LIFETIME_DAYS days (until ${tls.notAfter.toInstant()})")
        }
        val echoed = response.senderNonce?.takeIf { it.isNotEmpty() }
        if (echoed != null && !echoed.contentEquals(nonce)) return Verdict.Forged("the reply carries another nonce than ours")

        val chain = ArrayList<X509Certificate>()
        chain += parse(response.clientAuthCertificate) ?: return Verdict.Forged("the device certificate does not parse")
        for ((i, der) in response.intermediateCertificates.withIndex()) {
            chain += parse(der) ?: return Verdict.Forged("intermediate certificate ${i + 1} does not parse")
        }
        if (chain.size > MAX_CHAIN) return Verdict.Forged("${chain.size} certificates: too many")
        val path = when (val p = CastCertPath.find(chain, roots, now)) {
            is CastCertPath.Result.Ok -> p
            is CastCertPath.Result.Fail -> return when (p.kind) {
                CastCertPath.Kind.Date -> Verdict.Unverified("device certificate chain out of date: ${p.reason}", clock = true)
                CastCertPath.Kind.Unchecked -> Verdict.Unverified(p.reason)
                CastCertPath.Kind.Invalid -> Verdict.Forged(p.reason)
            }
        }
        val hash = when (response.hash) {
            HASH_SHA1 -> "SHA1"
            HASH_SHA256 -> "SHA256"
            else -> return Verdict.Unverified("unknown hash algorithm ${response.hash}")
        }
        val leaf = path.path.first()
        val signed = runCatching {
            Signature.getInstance("${hash}withRSA").run {
                initVerify(leaf.publicKey)
                update(echoed ?: ByteArray(0))
                update(tlsDer)
                verify(response.signature)
            }
        }.getOrDefault(false)
        if (!signed) return Verdict.Forged("the signature over the nonce and the TLS certificate does not verify")
        return Verdict.Ok(
            deviceKey = CastRoots.sha256Hex(leaf.publicKey.encoded),
            chain = path.path.map { commonName(it.subjectX500Principal) },
            hash = hash.lowercase(),
            nonceEchoed = echoed != null,
            audioOnly = path.path.any { it.hasAudioOnlyPolicy() },
            graced = path.graced,
        )
    }

    /** What a [verdict] does to the connection, and the journal's line about it. */
    class Decision(
        /** Null: the connection goes on. */
        val error: CastError?,
        /**
         * The device key the connection carries ([com.allcast.cast.CastConnection.deviceIdentity]): null unless Ok, and
         * null when it is another device's than the one expected (even in a « WOULD REFUSE »: the key the cast first
         * proved stays the reference).
         */
        val deviceKey: String?,
        val line: String,
        /** The line reports a failure (or what would be one). */
        val failed: Boolean,
    )

    /**
     * The policy: [expectedDevice] is the device key a reconnection after signs of a restart must find again (null
     * otherwise). With [enforce]:
     * - Forged: refused ([CastError.NotAuthentic]; [CastError.ReceiverChanged] when a device key is expected).
     * - Unverified: goes on, encrypted but not authenticated, as before this check existed. When a device key is
     *   expected (the TLS certificate is not required then, so nothing else proves it is the same TV), this attempt
     *   fails with a retryable [CastError.Timeout], not [CastError.ReceiverChanged]: a timeout, an AuthError, a closed
     *   connection or a clock problem is no definite failure (a TV that just restarted may be slow to answer, or have no
     *   clock yet), so the reconnection goes on with its backoff and challenges again; when every attempt stays
     *   unverified, the cast stays lost and nothing is sent ([com.allcast.cast.CastController] journals why).
     * - Ok: goes on with its device key; refused when it is another than [expectedDevice]; an audio-only device is
     *   NotSupported (the core falls back to the device's next protocol).
     *
     * Without [enforce] ([ENFORCE] off), every refusal is only written: « deviceauth WOULD REFUSE ».
     */
    fun policy(verdict: Verdict, enforce: Boolean, expectedDevice: String?): Decision {
        // [key]: the device key a « WOULD REFUSE » still carries. Never another device's than [expectedDevice]: a
        // reconnection must not make it the cast's reference (CastController.reconnect keeps the key it first proved).
        fun refuse(error: CastError, why: String, key: String? = null): Decision =
            if (enforce) Decision(error, null, "deviceauth refused: $why", true)
            else Decision(null, key, "deviceauth WOULD REFUSE (not enforced): $why", true)
        return when (verdict) {
            Verdict.Skipped -> Decision(null, null, "deviceauth skipped: no TLS certificate", false)
            is Verdict.Ok -> {
                val ok = describe(verdict)
                when {
                    expectedDevice != null && verdict.deviceKey != expectedDevice ->
                        refuse(CastError.ReceiverChanged("deviceauth: another device key"), "another device than before the restart ($ok)")
                    verdict.audioOnly -> refuse(CastError.NotSupported("audio-only Cast device"), "audio-only Cast device ($ok)", verdict.deviceKey)
                    else -> Decision(null, verdict.deviceKey, "deviceauth ok: $ok${if (expectedDevice != null) ", the same device as before the restart" else ""}", false)
                }
            }
            is Verdict.Forged ->
                if (expectedDevice != null) refuse(CastError.ReceiverChanged("deviceauth: ${verdict.reason}"), verdict.reason)
                else refuse(CastError.NotAuthentic(verdict.reason), verdict.reason)
            is Verdict.Unverified -> {
                val why = verdict.reason + if (verdict.clock) " (check the phone's date and time)" else ""
                when {
                    expectedDevice == null -> Decision(null, null, "deviceauth unverified: $why; encrypted, not authenticated", true)
                    // No answer, an AuthError, a closed connection or a date check proves nothing either way (a TV
                    // that just restarted may answer slowly, or before its clock is set): this attempt fails as a
                    // timeout, which the reconnection retries with a fresh challenge; only a definite answer ends it.
                    enforce -> Decision(
                        CastError.Timeout("deviceauth unverified after a restart: ${verdict.reason}"), null,
                        "deviceauth unverified after a restart: $why; nothing sent, the next attempt challenges again", true,
                    )
                    else -> refuse(CastError.Timeout("deviceauth unverified after a restart: ${verdict.reason}"), "unverified after a restart: $why")
                }
            }
        }
    }

    /** `Chromecast-ABC ← Chromecast ICA ← Cast Root CA, sha256, nonce echoed`. */
    fun describe(ok: Verdict.Ok): String = buildString {
        append(ok.chain.joinToString(" ← "))
        append(", ").append(ok.hash)
        append(if (ok.nonceEchoed) ", nonce echoed" else ", nonce missing")
        if (ok.graced) append(", long-term certificates past their dates (grace)")
        if (ok.audioOnly) append(", audio-only")
    }

    internal const val DAY_MS = 24L * 3600 * 1000
    private const val MAX_CHAIN = 8

    /** Open Screen `kAudioOnlyPolicyBytes`: the OID 1.3.6.1.4.1.11129.2.5.2 in DER. */
    private val AUDIO_ONLY_OID = byteArrayOf(0x2B, 0x06, 0x01, 0x04, 0x01, 0xD6.toByte(), 0x79, 0x02, 0x05, 0x02)

    private fun X509Certificate.hasAudioOnlyPolicy(): Boolean =
        getExtensionValue("2.5.29.32")?.let { indexOf(it, AUDIO_ONLY_OID) >= 0 } ?: false

    internal fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    internal fun parse(der: ByteArray): X509Certificate? = runCatching {
        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }.getOrNull()

    /** The CN of [p] (RFC 2253 form, escapes kept), or the whole name when it has none. */
    fun commonName(p: X500Principal): String {
        val name = p.getName(X500Principal.RFC2253)
        return Regex("""(?:^|,)CN=((?:\\.|[^,\\])*)""").find(name)?.groupValues?.get(1) ?: name
    }

    internal fun rsaBits(c: X509Certificate): Int = (c.publicKey as? RSAPublicKey)?.modulus?.bitLength() ?: 0
}
