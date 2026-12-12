package com.allcast.protocol.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The live screen's sound: the codec picked for a receiver and the volume sent for the new stream. */
class ScreenAudioTest {
    @Test fun codecFromScreenStreamFormats() {
        // LG 75UP75009LC (doubletake's test profile, a CoreUtils TV): ALAC only.
        assertEquals(ScreenAudioCodec.Alac, ScreenAudioPolicy.choose(0x40000, 0).codec)
        // Apple TV and Roku: PCM, ALAC, AAC-LC, AAC-ELD: ALAC (Allcast has no AAC-ELD encoder for this stream).
        val roku = ScreenAudioPolicy.choose(0x1440800, 0)
        assertEquals(ScreenAudioCodec.Alac, roku.codec)
        assertNull(roku.warning)
        assertTrue(roku.describe(), roku.describe().contains("0x1440800 (supportedFormats.screenStream: PCM, ALAC, AAC-LC, AAC-ELD)"))
        // PCM only.
        assertEquals(ScreenAudioCodec.Pcm, ScreenAudioPolicy.choose(0x800, 0).codec)
        // AAC-ELD only (AirServer): ALAC anyway, with a warning.
        val eld = ScreenAudioPolicy.choose(0x1000000, 0)
        assertEquals(ScreenAudioCodec.Alac, eld.codec)
        assertTrue(eld.warning != null)
        // The receiver's formats win over its feature bits.
        assertEquals(ScreenAudioCodec.Pcm, ScreenAudioPolicy.choose(0x800, 1L shl 19).codec)
    }

    @Test fun codecFromFeatureBits() {
        val none = ScreenAudioPolicy.choose(null, 0)
        assertEquals(ScreenAudioCodec.Alac, none.codec)
        assertNull(none.mask)
        assertEquals(ScreenAudioCodec.Alac, ScreenAudioPolicy.choose(null, (1L shl 18) or (1L shl 19)).codec)
        val pcm = ScreenAudioPolicy.choose(null, 1L shl 18)
        assertEquals(ScreenAudioCodec.Pcm, pcm.codec)
        assertEquals(0x800L, pcm.mask)
        assertEquals("feature bits 18-21", pcm.source)
    }

    @Test fun codecs() {
        assertEquals(2, ScreenAudioCodec.Alac.ct)
        assertEquals(0x40000L, ScreenAudioCodec.Alac.audioFormat)
        assertEquals(1, ScreenAudioCodec.Pcm.ct)
        assertEquals(0x800L, ScreenAudioCodec.Pcm.audioFormat)
    }

    @Test fun initialVolume() {
        fun v(db: Double?, tv: Boolean = false) = ScreenAudioPolicy.initialVolume(db, tv).first
        assertEquals(-20.0, v(null), 0.0)
        assertEquals(-20.0, v(Double.NaN), 0.0)
        assertEquals(-20.0, v(-144.0), 0.0)
        assertEquals(-20.0, v(-144.0, tv = true), 0.0)
        assertEquals(-20.0, v(3.0), 0.0)
        assertEquals(-20.0, v(0.0), 0.0)
        assertEquals(-20.0, v(-0.5), 0.0) // Apple truncates: (-1, 0] is « loud ».
        assertEquals(-27.0, v(-30.0), 0.0)
        assertEquals(-27.0, v(-35.0), 0.0)
        assertEquals(-12.5, v(-12.5), 0.0)
        // A third-party TV: only invalid values are corrected.
        assertEquals(0.0, v(0.0, tv = true), 0.0)
        assertEquals(-35.0, v(-35.0, tv = true), 0.0)
        assertEquals(-20.0, v(null, tv = true), 0.0)
    }

    @Test fun thirdPartyTv() {
        assertTrue(ScreenAudioPolicy.thirdPartyTv((1L shl 49) or (1L shl 26)))
        assertTrue(ScreenAudioPolicy.thirdPartyTv((1L shl 49) or (1L shl 51)))
        assertEquals(false, ScreenAudioPolicy.thirdPartyTv(1L shl 49))
        assertEquals(false, ScreenAudioPolicy.thirdPartyTv(1L shl 26))
    }

    @Test fun volumeText() {
        assertEquals(-11.5, ScreenAudioPolicy.parseVolume("volume: -11.500000\r\n")!!, 0.0)
        assertEquals(-3.0, ScreenAudioPolicy.parseVolume("other: 1\r\nVolume:-3\r\n")!!, 0.0)
        assertNull(ScreenAudioPolicy.parseVolume("volume: loud\r\n"))
        assertNull(ScreenAudioPolicy.parseVolume(""))
        assertEquals("volume: -20.000000\r\n", ScreenAudioPolicy.volumeBody(-20.0))
    }
}
