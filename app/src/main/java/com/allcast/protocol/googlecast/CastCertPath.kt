package com.allcast.protocol.googlecast

import java.security.cert.X509Certificate
import java.util.Date

/**
 * The path from a receiver's deviceauth certificate to a Google Cast root, checked as Open Screen does it
 * (`boringssl_trust_store.cc` FindCertificatePath and VerifyCertificateChain, `cast_cert_validator.cc` VerifyDeviceCert),
 * written by hand on X509Certificate: the PKIX CertPathValidator behaves differently on Android's provider and on the
 * JDK of the tests (SHA-1, policies).
 *
 * - The device certificate: within its dates, RSA of 2048 bits or more, the same signature algorithm outside and inside
 *   its TBS, a key usage with digitalSignature.
 * - Each issuer, up to and including the root (the trust anchor, whose dates and own signature are not checked): within
 *   its dates, keyCertSign if it has a key usage, a CA by its basic constraints, its path length honoured, RSA of 2048
 *   bits or more, the same signature algorithm outside and inside, no policy mapping to or from anyPolicy, no critical
 *   extension but key usage, basic constraints and name constraints; the certificate it issued signed with RSA and
 *   SHA-1/256/384/512, and verified with its key.
 * - Name constraints are not checked: a chain that carries some is [Kind.Unchecked] (never seen on Cast chains; never
 *   refused for it).
 * - The extended key usage is not checked (Open Screen does not; Chromium asks for clientAuth when present).
 * - Long-term grace (Open Screen, b/416790717): when only dates fail, and every certificate of the chain was made for
 *   more than 5 years, the chain is checked again at the earliest notAfter minus 7 days, up to 15 years after the
 *   device certificate's own notAfter.
 */
internal object CastCertPath {
    enum class Kind {
        /** Only dates failed (a wrong phone clock explains it too). */
        Date,
        /** Something Allcast does not check (name constraints): neither proved nor disproved. */
        Unchecked,
        /** The chain is positively wrong (no path to a root, a bad signature, a broken rule). */
        Invalid,
    }

    sealed interface Result {
        /** [path]: the device certificate first, the root last. */
        class Ok(val path: List<X509Certificate>, val graced: Boolean) : Result
        class Fail(val kind: Kind, val reason: String) : Result
    }

    private const val OID_KEY_USAGE = "2.5.29.15"
    private const val OID_BASIC_CONSTRAINTS = "2.5.29.19"
    private const val OID_NAME_CONSTRAINTS = "2.5.29.30"
    private const val OID_POLICY_MAPPINGS = "2.5.29.33"
    private val ALLOWED_CRITICAL = setOf(OID_KEY_USAGE, OID_BASIC_CONSTRAINTS, OID_NAME_CONSTRAINTS)
    /** sha1/sha256/sha384/sha512 WithRSAEncryption. */
    private val RSA_SIGNATURES = setOf("1.2.840.113549.1.1.5", "1.2.840.113549.1.1.11", "1.2.840.113549.1.1.12", "1.2.840.113549.1.1.13")
    /** anyPolicy (2.5.29.32.0) as a DER OID. */
    private val ANY_POLICY = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x20, 0x00)
    private const val GRACE_MIN_VALIDITY_MS = 5L * 365 * DeviceAuth.DAY_MS
    private const val GRACE_MAX_MS = 15L * 365 * DeviceAuth.DAY_MS
    private const val GRACE_MARGIN_MS = 7L * DeviceAuth.DAY_MS

    private class Failure(val kind: Kind, val reason: String) : Exception(reason)

    /** [chain]: the device certificate, then the intermediates the receiver sent (any order). */
    fun find(chain: List<X509Certificate>, roots: List<X509Certificate>, now: Date): Result {
        val first = findAt(chain, roots, now)
        if (first is Result.Fail && first.kind == Kind.Date) {
            graceDate(chain, now)?.let { at ->
                return when (val again = findAt(chain, roots, at)) {
                    is Result.Ok -> Result.Ok(again.path, graced = true)
                    is Result.Fail -> again
                }
            }
        }
        return first
    }

    /** Open Screen GetLongTermGracePeriodDate. */
    private fun graceDate(chain: List<X509Certificate>, now: Date): Date? {
        val minNotAfter = chain.minOf { it.notAfter.time }
        val minValidity = chain.minOf { it.notAfter.time - it.notBefore.time }
        val leafNotAfter = chain.first().notAfter.time
        if (leafNotAfter > Long.MAX_VALUE - GRACE_MAX_MS) return null
        return if (minNotAfter <= now.time && now.time <= leafNotAfter + GRACE_MAX_MS && minValidity > GRACE_MIN_VALIDITY_MS) {
            Date(minNotAfter - GRACE_MARGIN_MS)
        } else null
    }

    private fun findAt(chain: List<X509Certificate>, roots: List<X509Certificate>, at: Date): Result {
        val leaf = chain.first()
        try {
            checkDates(leaf, at, "the device certificate")
            if (DeviceAuth.rsaBits(leaf) < DeviceAuth.MIN_RSA_BITS) throw Failure(Kind.Invalid, "the device key is not RSA of ${DeviceAuth.MIN_RSA_BITS} bits or more")
            checkSameAlgorithm(leaf, "the device certificate")
            val ku = leaf.keyUsage ?: throw Failure(Kind.Invalid, "the device certificate has no key usage")
            if (ku.isEmpty() || !ku[0]) throw Failure(Kind.Invalid, "the device certificate's key usage lacks digitalSignature")
        } catch (f: Failure) {
            return Result.Fail(f.kind, f.reason)
        }
        val errors = ArrayList<Failure>()
        val path = search(listOf(leaf), chain.drop(1), roots, at, errors)
        if (path != null) return Result.Ok(path, graced = false)
        // As Open Screen: the last path's error; dates first when one path failed on dates only, so the grace applies.
        val e = errors.firstOrNull { it.kind == Kind.Date } ?: errors.lastOrNull()
            ?: return Result.Fail(Kind.Invalid, "no path to a Google Cast root (issuer ${DeviceAuth.commonName(chain.last().issuerX500Principal)})")
        return Result.Fail(e.kind, e.reason)
    }

    /** Depth first: a root that issued the head first, then an intermediate not already in the path. */
    private fun search(
        path: List<X509Certificate>,
        intermediates: List<X509Certificate>,
        roots: List<X509Certificate>,
        at: Date,
        errors: MutableList<Failure>,
    ): List<X509Certificate>? {
        val head = path.last()
        for (root in roots) {
            if (root.subjectX500Principal != head.issuerX500Principal) continue
            val full = path + root
            try {
                checkChain(full, at)
                return full
            } catch (f: Failure) {
                errors += f
            }
        }
        for (ica in intermediates) {
            if (ica.subjectX500Principal != head.issuerX500Principal) continue
            if (path.any { it.subjectX500Principal == ica.subjectX500Principal }) continue
            search(path + ica, intermediates, roots, at, errors)?.let { return it }
        }
        return null
    }

    /** Open Screen VerifyCertificateChain over [path]: the device certificate first, the root (anchor) last. */
    private fun checkChain(path: List<X509Certificate>, at: Date) {
        var maxPathLen = path.size - 2
        for (j in path.size - 1 downTo 1) {
            val issuer = path[j]
            val subject = path[j - 1]
            val isRoot = j == path.size - 1
            val name = "« ${DeviceAuth.commonName(issuer.subjectX500Principal)} »"
            if (!isRoot) {
                checkDates(issuer, at, name)
                if (issuer.subjectX500Principal != issuer.issuerX500Principal) {
                    if (maxPathLen == 0) throw Failure(Kind.Invalid, "$name: path too long")
                    maxPathLen--
                }
            }
            issuer.keyUsage?.let { ku -> if (ku.size <= 5 || !ku[5]) throw Failure(Kind.Invalid, "$name: key usage lacks keyCertSign") }
            val bc = issuer.basicConstraints
            if (bc < 0) throw Failure(Kind.Invalid, "$name is not a CA")
            if (bc != Int.MAX_VALUE) {
                if (bc > 255) throw Failure(Kind.Invalid, "$name: path length $bc")
                if (bc < maxPathLen) maxPathLen = bc
            }
            checkSameAlgorithm(issuer, name)
            if (DeviceAuth.rsaBits(issuer) < DeviceAuth.MIN_RSA_BITS) throw Failure(Kind.Invalid, "$name: key not RSA of ${DeviceAuth.MIN_RSA_BITS} bits or more")
            if (issuer.getExtensionValue(OID_NAME_CONSTRAINTS) != null) throw Failure(Kind.Unchecked, "$name carries name constraints, which Allcast does not check")
            issuer.getExtensionValue(OID_POLICY_MAPPINGS)?.let {
                if (DeviceAuth.indexOf(it, ANY_POLICY) >= 0) throw Failure(Kind.Invalid, "$name maps anyPolicy")
            }
            issuer.criticalExtensionOIDs.orEmpty().firstOrNull { it !in ALLOWED_CRITICAL }?.let {
                throw Failure(Kind.Invalid, "$name has an unknown critical extension $it")
            }
            if (subject.sigAlgOID !in RSA_SIGNATURES) throw Failure(Kind.Invalid, "« ${DeviceAuth.commonName(subject.subjectX500Principal)} » signed with ${subject.sigAlgName}")
            val ok = runCatching { subject.verify(issuer.publicKey); true }.getOrDefault(false)
            if (!ok) throw Failure(Kind.Invalid, "« ${DeviceAuth.commonName(subject.subjectX500Principal)} »: signature by $name does not verify")
        }
    }

    private fun checkDates(c: X509Certificate, at: Date, name: String) {
        if (at.before(c.notBefore) || at.after(c.notAfter)) {
            throw Failure(Kind.Date, "$name is valid from ${c.notBefore.toInstant()} to ${c.notAfter.toInstant()}")
        }
    }

    /** The AlgorithmIdentifier outside the TBS equals the one inside (BoringSSL X509_ALGOR_cmp). */
    private fun checkSameAlgorithm(c: X509Certificate, name: String) {
        val outer = runCatching { Der.children(c.encoded)[1] }.getOrNull()
        val inner = runCatching {
            val tbs = Der.children(c.tbsCertificate)
            // [0] version is optional: the signature AlgorithmIdentifier follows the serial number.
            tbs[if (tbs[0][0] == 0xA0.toByte()) 2 else 1]
        }.getOrNull()
        if (outer == null || inner == null || !outer.contentEquals(inner)) throw Failure(Kind.Invalid, "$name: signature algorithms differ")
    }

    /** Just enough DER to split a SEQUENCE into its elements (each with its tag and length). */
    object Der {
        fun children(seq: ByteArray): List<ByteArray> {
            val (start, end) = body(seq, 0)
            val out = ArrayList<ByteArray>()
            var i = start
            while (i < end) {
                val (bStart, bEnd) = body(seq, i)
                if (bEnd > end) throw IllegalArgumentException("element past its sequence")
                out += seq.copyOfRange(i, bEnd)
                i = bEnd
            }
            return out
        }

        /** The start and end of the content of the element at [at]. */
        private fun body(b: ByteArray, at: Int): Pair<Int, Int> {
            var i = at + 1
            val first = b[i++].toInt() and 0xFF
            val len = if (first < 0x80) first else {
                val n = first and 0x7F
                require(n in 1..4) { "bad length" }
                var l = 0
                repeat(n) { l = (l shl 8) or (b[i++].toInt() and 0xFF) }
                require(l >= 0) { "bad length" }
                l
            }
            require(i + len <= b.size) { "truncated" }
            return i to i + len
        }
    }
}
