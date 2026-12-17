package com.allcast.protocol.googlecast

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The embedded Google Cast roots are the published ones (CastRoots' comment has the sources). */
class CastRootsTest {
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun theRootsHaveTheirPublishedFingerprints() {
        assertEquals(
            listOf(
                "809af14700b3fe2611ad597eb1584d6354313b64ccdb3390f097fa3e5826d6ca",
                "caf6d1e37b532203e01a76bf07187bb731ccd38801565ab2211a2c0ab7f3bc46",
            ),
            CastRoots.ALL.map { sha256(it.encoded) },
        )
        assertEquals(listOf(969, 967), CastRoots.ALL.map { it.encoded.size })
    }

    @Test fun theRootsParseAsTheCastCas() {
        val (cast, eureka) = CastRoots.ALL
        assertEquals("Cast Root CA", DeviceAuth.commonName(cast.subjectX500Principal))
        assertEquals("Eureka Root CA", DeviceAuth.commonName(eureka.subjectX500Principal))
        for (root in CastRoots.ALL) {
            assertEquals(root.subjectX500Principal, root.issuerX500Principal)
            assertTrue(root.basicConstraints >= 0)
            root.verify(root.publicKey) // Self-signed.
        }
        assertEquals(2, cast.basicConstraints)
        assertEquals(2034, java.time.ZonedDateTime.ofInstant(cast.notAfter.toInstant(), java.time.ZoneOffset.UTC).year)
        assertEquals(2032, java.time.ZonedDateTime.ofInstant(eureka.notAfter.toInstant(), java.time.ZoneOffset.UTC).year)
    }
}
