package com.allcast.protocol.googlecast

import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * The Google Cast device roots a receiver's deviceauth chain must lead to ([DeviceAuth]). The same two certificates
 * Chrome and Open Screen trust (openscreen `CastTrustStore::Create`), byte for byte:
 *
 * - **Cast Root CA** (C=US, ST=California, L=Mountain View, O=Google Inc, OU=Cast), serial 02, 969 bytes,
 *   2014-04-02 17:34:26Z to 2034-03-28 17:34:26Z, sha1WithRSA, RSA-2048, CA pathlen 2.
 *   SHA-256 of the DER: `809af14700b3fe2611ad597eb1584d6354313b64ccdb3390f097fa3e5826d6ca`.
 * - **Eureka Root CA** (OU=Google TV), serial 01, 967 bytes, 2012-12-17 22:39:33Z to 2032-12-12 22:39:33Z, sha1WithRSA,
 *   RSA-2048, CA, no key usage.
 *   SHA-256 of the DER: `caf6d1e37b532203e01a76bf07187bb731ccd38801565ab2211a2c0ab7f3bc46`.
 *
 * Sources, all four with the same bytes (checked 2026-12-17):
 * - openscreen main, `cast/common/certificate/cast_root_ca_cert_der-inc.h` and `eureka_root_ca_der-inc.h`
 *   (https://chromium.googlesource.com/openscreen/+/refs/heads/main/cast/common/certificate/);
 * - Chromium 100.0.4896.0, `components/cast_certificate/cast_root_ca_cert_der-inc.h` and `eureka_root_ca_der-inc.h`;
 * - ente, `mobile/apps/photos/plugins/ente_cast/lib/src/cast/cast_trust_anchors.dart` (independent of Google);
 * - backkem/go-lp2p, `cast/roots/cast_root_ca.der` and `eureka_root_ca.der` (independent of Google).
 *
 * The Cast CRL Root CA is left out: Allcast does not check Cast revocation lists (docs/research/google-cast.md §5.1).
 * Each root is checked against its fingerprint when loaded: a root that differs throws, it is never trusted.
 */
object CastRoots {
    const val CAST_ROOT_SHA256 = "809af14700b3fe2611ad597eb1584d6354313b64ccdb3390f097fa3e5826d6ca"
    const val EUREKA_ROOT_SHA256 = "caf6d1e37b532203e01a76bf07187bb731ccd38801565ab2211a2c0ab7f3bc46"

    private const val CAST_ROOT_B64 =
        "MIIDxTCCAq2gAwIBAgIBAjANBgkqhkiG9w0BAQUFADB1MQswCQYDVQQGEwJVUzETMBEGA1UECAwKQ2FsaWZvcm5pYTEWMBQGA1UE" +
            "BwwNTW91bnRhaW4gVmlldzETMBEGA1UECgwKR29vZ2xlIEluYzENMAsGA1UECwwEQ2FzdDEVMBMGA1UEAwwMQ2FzdCBSb290IENB" +
            "MB4XDTE0MDQwMjE3MzQyNloXDTM0MDMyODE3MzQyNlowdTELMAkGA1UEBhMCVVMxEzARBgNVBAgMCkNhbGlmb3JuaWExFjAUBgNV" +
            "BAcMDU1vdW50YWluIFZpZXcxEzARBgNVBAoMCkdvb2dsZSBJbmMxDTALBgNVBAsMBENhc3QxFTATBgNVBAMMDENhc3QgUm9vdCBD" +
            "QTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBALrZZZ3aOdPBd/bU0K6PWAhoOUqV7XDP/XkIqarl6binLaBnR4qeyc9w" +
            "swWHaRHscJiXw+bDw+u9xrA9/E/BXjif2s9zMAZbeTfBXoyHR5SaQZIq1pXEcVwnXQixgMaSvRvjQZeh7HWfVZ4+n48cx2VkB9Oz" +
            "lqEEn5HE3gp7bNnIwHgxoBlCqeiD48788c7CLiRGlQkZysBGsuUButdP87/2aa2ZBPqgBzkO5t9RRwfA5KlcS5TFL7OgMH/nlWuy" +
            "rzIN8YzVbct7R6cIq8sno03PSlrxBdH4YsUQKnRpquZLlvub2GPkWGbTrYpu/3te+aVWHi2CMVvw4iTmQUofrhMCAwEAAaNgMF4w" +
            "DwYDVR0TBAgwBgEB/wIBAjAdBgNVHQ4EFgQUfJoefd95VLzXzF7KmYZFeWV0KBkwHwYDVR0jBBgwFoAUfJoefd95VLzXzF7KmYZF" +
            "eWV0KBkwCwYDVR0PBAQDAgEGMA0GCSqGSIb3DQEBBQUAA4IBAQCA9Fr7PSgZUSDX1PsSl0pl8lg1kncwavHXtlEaf5rNx3sDQq1V" +
            "agCv8OEGwr1reHXb/kERU0o5u5o6xlk0Lywz47LWXH/deOtxWznag5DFMeI/I+/a6ystd17ew0PSyWtZgsrV7fqhZFvL8Q0aYuGc" +
            "6KcYcPBfF5b47Ybbrh3gzz5dLu4WbZUrPP2X8wVaJGhNObb45Fi69eAmeFHFW11OCeVsR4t6Wi6JU+bMNlsmPPhyQwKC0ivN8NOj" +
            "7BM+UtWDPQfcHUNlejMCAaPOt9ZgUTsJwiOKMv6YGWBik4XNNEbb1SMPedp3ACoCbYNYzgN3NeGjIJPCSqKkRhx1LB9N"

    private const val EUREKA_ROOT_B64 =
        "MIIDwzCCAqugAwIBAgIBATANBgkqhkiG9w0BAQUFADB8MQswCQYDVQQGEwJVUzETMBEGA1UECAwKQ2FsaWZvcm5pYTEWMBQGA1UE" +
            "BwwNTW91bnRhaW4gVmlldzETMBEGA1UECgwKR29vZ2xlIEluYzESMBAGA1UECwwJR29vZ2xlIFRWMRcwFQYDVQQDDA5FdXJla2Eg" +
            "Um9vdCBDQTAeFw0xMjEyMTcyMjM5MzNaFw0zMjEyMTIyMjM5MzNaMHwxCzAJBgNVBAYTAlVTMRMwEQYDVQQIDApDYWxpZm9ybmlh" +
            "MRYwFAYDVQQHDA1Nb3VudGFpbiBWaWV3MRMwEQYDVQQKDApHb29nbGUgSW5jMRIwEAYDVQQLDAlHb29nbGUgVFYxFzAVBgNVBAMM" +
            "DkV1cmVrYSBSb290IENBMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuRHQ6hLcMuHfXDNrGXMdnZ7QOXa/pYQJpv1u" +
            "bencjzZO6YgCvZ/06ET9TPWaAlZqRypjbFhFzHxmJNx5ecMqpLKLoPeitc0Gftu+7AyG8g0kYHSEyikjhALYp+078ewmR1TjsS3m" +
            "ZA/2csXpmFIXwPzyLCDIQPhHyTKeO5exi/WYJHBjZhnBUugEBT1fjbzYS693mG8feNG2UCdN5OwUaWcfWK+poBEmPJQyB3/X6Wkf" +
            "rj9PY4qPidbyGXhcIY6xtlfYwOHufW7d8ToKavG6//mDL9y1pCAXYzbvyGIZzFbOsuoxiUt4WMG/AxOZ4BLyiKqblNrddnkXHjTR" +
            "CsQHRQIDAQABo1AwTjAdBgNVHQ4EFgQURE4qR1jYuUiR9k/OdKkdMpqNjekwHwYDVR0jBBgwFoAURE4qR1jYuUiR9k/OdKkdMpqN" +
            "jekwDAYDVR0TBAUwAwEB/zANBgkqhkiG9w0BAQUFAAOCAQEAP8gmoG5cBUB5oZipM95odIXurrccM1mwEd6f9E/T61EJfUd+blGF" +
            "9FTNg5glsbqwV+yT2xLi7FFJepZzm8iWbYWM0+E8+jLiWAx3bYcMNAGqMKl24MDn214b6RAwpOAJSSa5WM1aB+VQdd6aO/ZTfrFT" +
            "XkUnTxfjCDOyUAq79PwllyneQXUw+nc4qmWKc0/qEXvrfBdgJw68PnZS2IvtGvjrN7sR/a5wFwr+4K0Gsx9pinIEwsAzC9YvY0wz" +
            "ERS4YjaIxQNlARmj7wC7bw6S/zQcodYx0Fxen5l9x8q9fHIL9Fylfm4EqNKZLFEBFP6iSPB+voQNtNPi8w593ov1Mw=="

    /** The DER of each root, checked against its fingerprint (throws when one differs). */
    internal val DER: List<ByteArray> by lazy {
        listOf(CAST_ROOT_B64 to CAST_ROOT_SHA256, EUREKA_ROOT_B64 to EUREKA_ROOT_SHA256).map { (b64, sha) ->
            val der = Base64.getDecoder().decode(b64)
            val got = sha256Hex(der)
            check(got == sha) { "embedded Cast root differs from its fingerprint: $got, not $sha" }
            der
        }
    }

    /** Both roots, parsed: what [DeviceAuth.verify] trusts by default. */
    val ALL: List<X509Certificate> by lazy {
        val cf = CertificateFactory.getInstance("X.509")
        DER.map { cf.generateCertificate(it.inputStream()) as X509Certificate }
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
