package com.allcast.protocol.airplay.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

fun hex(s: String): ByteArray {
    val c = s.filter { it.isLetterOrDigit() }
    return ByteArray(c.length / 2) { c.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

/** The primitives against their RFCs' own test vectors, and against the JDK's implementations on random inputs. */
class CryptoVectorsTest {
    // ---- RFC 8439 ----

    @Test fun poly1305Rfc8439_2_5_2() {
        val key = hex("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b")
        val tag = Poly1305.mac(key, "Cryptographic Forum Research Group".toByteArray())
        assertEquals("a8061dc1305136c6c22b8baf0c0127a9", tag.toHex())
    }

    @Test fun chacha20BlockRfc8439_2_3_2() {
        val key = hex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val nonce = hex("000000090000004a00000000")
        val block = ChaCha20.block(key, nonce, 1)
        assertEquals(
            "10f1e7e4d13b5915500fdd1fa32071c4c7d1f4c733c068030422aa9ac3d46c4e" +
                "d2826446079faa0914c2d705d98b02a2b5129cd1de164eb9cbd083e8a2503c4e",
            block.toHex(),
        )
    }

    @Test fun aeadRfc8439_2_8_2() {
        val pt = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, " +
            "sunscreen would be it.").toByteArray()
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("070000004041424344454647")
        val sealed = ChaCha20Poly1305.seal(key, nonce, pt, aad)
        val ct = "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b" +
            "1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc" +
            "3ff4def08e4b7a9de576d26586cec64b6116"
        assertEquals(ct + "1ae10b594f09e26a7e902ecbd0600691", sealed.toHex())
        assertArrayEquals(pt, ChaCha20Poly1305.open(key, nonce, sealed, aad))
        // A flipped bit anywhere, or another AAD, fails.
        sealed[3] = (sealed[3].toInt() xor 1).toByte()
        assertNull(ChaCha20Poly1305.open(key, nonce, sealed, aad))
        sealed[3] = (sealed[3].toInt() xor 1).toByte()
        assertNull(ChaCha20Poly1305.open(key, nonce, sealed, hex("00")))
    }

    @Test fun aeadMatchesJdk() {
        val rnd = Random(7)
        for (len in listOf(0, 1, 15, 16, 17, 63, 64, 65, 1024, 3000)) {
            val key = ByteArray(32).also(rnd::nextBytes)
            val nonce = ByteArray(12).also(rnd::nextBytes)
            val aad = ByteArray(len % 13).also(rnd::nextBytes)
            val pt = ByteArray(len).also(rnd::nextBytes)
            val c = Cipher.getInstance("ChaCha20-Poly1305")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            c.updateAAD(aad)
            assertArrayEquals("len $len", c.doFinal(pt), ChaCha20Poly1305.seal(key, nonce, pt, aad))
        }
    }

    /** One cipher reused for a stream's messages, sealed in place with the AAD in the same array: as the one-shot form. */
    @Test fun reusedCipherSealsInPlace() {
        val rnd = Random(11)
        val key = ByteArray(32).also(rnd::nextBytes)
        val cipher = ChaChaPoly(key)
        for ((counter, len) in listOf(0, 1, 64, 1000, 17).withIndex()) {
            val header = ByteArray(128).also(rnd::nextBytes)
            val pt = ByteArray(len).also(rnd::nextBytes)
            val frame = header + pt + ByteArray(16)
            cipher.seal(counter.toLong(), frame, 0, 128, frame, 128, len, 128 + len)
            val nonce = ChaCha20Poly1305.counterNonce(counter.toLong())
            assertArrayEquals("len $len", ChaCha20Poly1305.seal(key, nonce, pt, header), frame.copyOfRange(128, frame.size))
            val back = frame.copyOf()
            assertTrue(cipher.open(nonce, back, 0, 128, back, 128, len, 128 + len))
            assertArrayEquals(pt, back.copyOfRange(128, 128 + len))
            back[3] = (back[3] + 1).toByte()
            assertFalse(cipher.open(nonce, back, 0, 128, back, 128, len, 128 + len))
        }
    }

    @Test fun hapNonces() {
        assertEquals(12, ChaCha20Poly1305.labelNonce("PS-Msg05").size)
        assertEquals("00000000" + "PS-Msg05".toByteArray().toHex(), ChaCha20Poly1305.labelNonce("PS-Msg05").toHex())
        assertEquals("000000000100000000000000", ChaCha20Poly1305.counterNonce(1).toHex())
        assertEquals("000000000201000000000000", ChaCha20Poly1305.counterNonce(0x102).toHex())
    }

    // ---- RFC 7748 ----

    @Test fun x25519Rfc7748_5_2() {
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            X25519.scalarMult(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
            ).toHex(),
        )
        assertEquals(
            "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            X25519.scalarMult(
                hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"),
            ).toHex(),
        )
    }

    @Test fun x25519Iterated() {
        var k = ByteArray(32).also { it[0] = 9 }
        var u = k.copyOf()
        val once = X25519.scalarMult(k, u)
        assertEquals("422c8e7a6227d7bca1350b3e2bb7279f7897b87bb6854b783c60e80311ae3079", once.toHex())
        repeat(1000) { val r = X25519.scalarMult(k, u); u = k; k = r }
        assertEquals("684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51", k.toHex())
    }

    @Test fun x25519Rfc7748_6_1() {
        val a = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val b = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", X25519.publicKey(a).toHex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", X25519.publicKey(b).toHex())
        val k = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(k, X25519.sharedSecret(a, X25519.publicKey(b)).toHex())
        assertEquals(k, X25519.sharedSecret(b, X25519.publicKey(a)).toHex())
    }

    @Test fun x25519MatchesJdk() {
        val rnd = Random(11)
        val kf = KeyFactory.getInstance("XDH")
        repeat(5) {
            val a = ByteArray(32).also(rnd::nextBytes)
            val b = ByteArray(32).also(rnd::nextBytes)
            val bPub = X25519.publicKey(b)
            val ka = KeyAgreement.getInstance("XDH")
            ka.init(kf.generatePrivate(XECPrivateKeySpec(NamedParameterSpec.X25519, a)))
            val u = BigInteger(1, bPub.reversedArray())
            ka.doPhase(kf.generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u)), true)
            assertArrayEquals(ka.generateSecret(), X25519.sharedSecret(a, bPub))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun x25519RejectsLowOrderPoint() {
        X25519.sharedSecret(ByteArray(32) { 1 }, ByteArray(32))
    }

    // ---- RFC 8032 ----

    private fun ed(seed: String, pub: String, msg: String, sig: String) {
        val s = hex(seed)
        assertEquals(pub, Ed25519.publicKey(s).toHex())
        val signature = Ed25519.sign(s, hex(msg))
        assertEquals(sig, signature.toHex())
        assertTrue(Ed25519.verify(hex(pub), hex(msg), signature))
        assertFalse(Ed25519.verify(hex(pub), hex(msg) + 0, signature))
        val bad = signature.copyOf().also { it[10] = (it[10].toInt() xor 4).toByte() }
        assertFalse(Ed25519.verify(hex(pub), hex(msg), bad))
    }

    @Test fun ed25519Rfc8032Test1() = ed(
        "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
        "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
        "",
        "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
    )

    @Test fun ed25519Rfc8032Test2() = ed(
        "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
        "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
        "72",
        "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
    )

    @Test fun ed25519Rfc8032Test3() = ed(
        "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
        "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
        "af82",
        "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
    )

    @Test fun ed25519MatchesJdk() {
        val rnd = Random(3)
        val kf = KeyFactory.getInstance("Ed25519")
        repeat(4) { i ->
            val seed = ByteArray(32).also(rnd::nextBytes)
            val msg = ByteArray(i * 37).also(rnd::nextBytes)
            val sig = Signature.getInstance("Ed25519")
            sig.initSign(kf.generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, seed)))
            sig.update(msg)
            assertArrayEquals(sig.sign(), Ed25519.sign(seed, msg))
        }
    }

    // ---- RFC 5869 ----

    @Test fun hkdfRfc5869Case1() {
        val okm = Hkdf.derive(
            "HmacSHA256", hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"), hex("000102030405060708090a0b0c"),
            hex("f0f1f2f3f4f5f6f7f8f9"), 42,
        )
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.toHex())
    }

    @Test fun hkdfRfc5869Case3NoSalt() {
        val okm = Hkdf.derive("HmacSHA256", hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"), ByteArray(0), ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.toHex())
    }

    // ---- SRP ----

    /** RFC 5054 Appendix B (1024-bit group, SHA-1): k, x, v, A, B, u and the premaster secret. */
    @Test fun srpRfc5054AppendixB() {
        val math = SrpMath(SrpGroup.RFC5054_1024, "SHA-1")
        val salt = hex("BEB25379D1A8581EB5A727673A2441EE")
        val a = BigInteger("60975527035CF2AD1989806F0407210BC81EDC04E2762A56AFD529DDDA2D4393", 16)
        val b = BigInteger("E487CB59D31AC550471E81F00F6928E01DDA08E974A004F49E61F5D105284D20", 16)
        assertEquals(BigInteger("7556AA045AEF2CDD07ABAF0F665C3E818913186F", 16), math.k)
        val x = math.x(salt, "alice", "password123")
        assertEquals(BigInteger("94B7555AABE9127CC58CCF4993DB6CF84D16C124", 16), x)
        val v = math.verifier(x)
        assertEquals(
            BigInteger(
                "7E273DE8696FFC4F4E337D05B4B375BEB0DDE1569E8FA00A9886D8129BADA1F1822223CA1A605B530E379BA4729FDC59F105B478" +
                    "7E5186F5C671085A1447B52A48CF1970B4FB6F8400BBF4CEBFBB168152E08AB5EA53D15C1AFF87B2B9DA6E04E058AD51CC72BFC9" +
                    "033B564E26480D78E955A5E29E7AB245DB2BE315E2099AFB",
                16,
            ),
            v,
        )
        val n = SrpGroup.RFC5054_1024.n
        val bPub = math.k.multiply(v).add(SrpGroup.RFC5054_1024.g.modPow(b, n)).mod(n)
        assertEquals(
            BigInteger(
                "BD0C61512C692C0CB6D041FA01BB152D4916A1E77AF46AE105393011BAF38964DC46A0670DD125B95A981652236F99D9B681CBF8" +
                    "7837EC996C6DA04453728610D0C6DDB58B318885D7D82C7F8DEB75CE7BD4FBAA37089E6F9C6059F388838E7A00030B331EB76840" +
                    "910440B1B27AAEAEEB4012B7D7665238A8E3FB004B117B58",
                16,
            ),
            bPub,
        )
        val client = SrpClient("alice", "password123", math, a)
        assertEquals(
            BigInteger(
                "61D5E490F6F1B79547B0704C436F523DD0E560F0C64115BB72557EC44352E8903211C04692272D8B2D1A5358A2CF1B6E0BFCF99F" +
                    "921530EC8E39356179EAE45E42BA92AEACED825171E1E8B9AF6D9C03E1327F44BE087EF06530E69F66615261EEF54073CA11CF58" +
                    "58F0EDFDFE15EFEAB349EF5D76988A3672FAC47B0769447B",
                16,
            ),
            client.publicKey,
        )
        assertEquals(BigInteger("CE38B9593487DA98554ED47D70A7AE5F462EF019", 16), math.u(client.publicKey, bPub))
        client.process(salt, SrpMath.bytes(bPub))
        assertEquals(
            BigInteger(
                "B0DC82BABCF30674AE450C0287745E7990A3381F63B387AAF271A10D233861E359B48220F7C4693C9AE12B0A6F67809F0876E2D0" +
                    "13800D6C41BB59B6D5979B5C00A172B4A2A5903A0BDCAF8A709585EB2AFAFA8F3499B200210DCC1F10EB33943CD67FC88A2F39A4" +
                    "BE5BEC4EC0A3212DC346D7E474B29EDE8A469FFECA686E5A",
                16,
            ),
            client.premaster,
        )
    }

    /**
     * HAP's SRP (3072-bit, SHA-512, `Pair-Setup`): a vector made with srptools 2.0 (what pyatv uses) and checked
     * against an independent implementation of OwnTone's formulas, same fixed a, b and salt.
     */
    @Test fun srpHap3072Sha512() {
        val salt = hex("a1b2c3d4e5f60718293a4b5c6d7e8f90")
        val a = BigInteger("5f".repeat(32), 16)
        val bPub = hex(
            "18e5782b20a6541d32a2552e728aa21f6952f55bd3b4eb394a444d6f52550687153c843348833805bd5b32b90c297f41b7e2ac8b782fc2" +
                "19cddd0c3a5443c6ded4975ca6147848e704ae469a6227ca7ff270ffbb5700b79f9caa3d058c4431a20f54c6e3541c28835cf32c2460" +
                "6021232cf0a2750533808c83db87de5f1dd1b16ae689231fcad42fe862b4757a0da14679ce6ff5172746b0d77d0cb336307a513f816d" +
                "b655907cfccc3dd4b3a0d8273675ac1d80c85b6c1250b4a1c6ee6c5fcdc261abfca4c09360e2015549b8d8c316a09c9d23833f1e74e8" +
                "af96b59eb2662465301c318ca3e9e29ca328417fd2f81446391828716c9ce59c30a1ef6766de3056e358f43a08df3a909b66ec9a1679" +
                "1427b2c8af292181c0c1bbc295389335513fb912019143548c8efd367193d3cd4ac7f37e2e56bc5454d51afbed17a1c1ed6dfa3783ed" +
                "f1243d0f78050716bfae981d30382cd1f1b20d35b20b56e11edfe3ae5eed08d0b6665d54c3b9169d256d8fecc7b956291c865cdbf0d4" +
                "8471735af6",
        )
        val client = SrpClient("Pair-Setup", "1234", SrpMath(SrpGroup.RFC5054_3072), a)
        assertEquals(
            "2daf93542a8e905defdf1f1749a5cc9e412028bd2db074b10d77e84f1e16b240467ff510c2e689ff9f8f34b96f45c363711f23b6d522c6" +
                "be1b2e3dd0f69be08a321da3039a249c4fb8749236dc036d4b4869b5f41bded081468f51c13027974f3f267d88e28102c77783e41952" +
                "817b3b3bb8676d0685adc7b0e19f3aff13562ba253168de192e886ed49db44cbc5a17b64e23e0bfb48f2bfc43f01dea47a3d4b8b1bce" +
                "8fc42567f0824d35173146e45a1438915cab0ca57b53f9df4f0fee918470457aa46e7777720853e6a0d7f6c315fcef05ce6f38646850" +
                "3adddbb639b59c6ae31dd047c01630891b1f851045d75a32b0efafc5fa93f9c544a8aaf9982c34e64f3325a52616a7306224912d9e1b" +
                "4f4b6510b33cee60f233a59c02301d47652bc8cf5d1e0580499ee63a66ea1420bdb704ff74efe8a090f4a096927d6e190c53d19b2826" +
                "96722dc9d777a9f8df556cf1598bf80e82d98866ebe8c850942585503dbcee9c1fc6af59cd1557669bdd429fd3c90f26f91da508fac2" +
                "2422749cc6",
            client.publicKeyBytes.toHex(),
        )
        val m1 = client.process(salt, bPub)
        assertEquals(
            "4e2ac66dddd7a758c147aca3e322f7aa72ed03f546cba5920a460e58b8cee9b552acf3ba195c1c8ebc6b0de4ad65a0ea3200aeeec8443b" +
                "48ae8be1fcf2b285dc",
            client.sessionKey!!.toHex(),
        )
        assertEquals(
            "73c8a634f7458e290f6637d0d3530b7d45debb1e83f8af3d3fd6bdb06bdd559dbf90d99708dde948800821e613193d6b7ba283953cbf2a" +
                "cf6d3e8900f50c11b8",
            m1.toHex(),
        )
        assertTrue(
            client.verifyServer(
                hex(
                    "1c1e0d67da120599e7226c1f71ab5fc04748fa2661f1f531179503ffcdba489db81675fcf3b88819d044ddbbf02c73d70fe6de4589" +
                        "29a2f334c097c768d05995",
                ),
            ),
        )
        assertFalse(client.verifyServer(ByteArray(64)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun srpRejectsZeroB() {
        SrpClient("Pair-Setup", "1234").process(hex("01"), SrpMath.bytes(SrpGroup.RFC5054_3072.n))
    }
}
