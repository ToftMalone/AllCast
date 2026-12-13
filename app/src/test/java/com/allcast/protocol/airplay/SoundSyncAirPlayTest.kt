package com.allcast.protocol.airplay

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.FrameBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * « Synchro du son » on AirPlay's live screen: the sound's sync packets map its samples to times moved by the offset
 * (the receiver plays them that much later), at once when it changes live; the volume body the keys send.
 */
class SoundSyncAirPlayTest {
    private val loop = InetAddress.getLoopbackAddress()

    private fun ntpOf(sync: ByteArray): Long = (AudioFraming.u32(sync, 8) shl 32) or AudioFraming.u32(sync, 12)

    private fun receive(s: DatagramSocket): ByteArray {
        val buf = ByteArray(2048)
        val p = DatagramPacket(buf, buf.size)
        s.receive(p)
        return buf.copyOf(p.length)
    }

    @Test fun shiftMovesTheSyncTimes() {
        val rx = DatagramSocket(0, loop).apply { soTimeout = 2000 }
        val rxControl = DatagramSocket(0, loop).apply { soTimeout = 2000 }
        val bus = FrameBus().apply { setAudioFormat(AudioFormat(44_100, 2, AudioCodec.Pcm16)) }
        val a = MirrorAudio(
            DatagramSocket(0, loop), DatagramSocket(0, loop),
            InetSocketAddress(loop, rx.localPort), InetSocketAddress(loop, rxControl.localPort),
            ByteArray(32) { 1 }, bus, 7497,
        )
        try {
            val now = System.nanoTime() / 1000
            val block = ByteArray(1024 * 4) { 9 }
            a.feed(block, now, now + 1000)
            val first = receive(rxControl)
            val rtp0 = AudioFraming.u32(first, 16)
            val ntp0 = ntpOf(first)
            // +120 ms live: a sync goes out with the next packet, its samples 120 ms later than their capture.
            a.setShiftUs(120_000)
            a.feed(block, now + 1024 * 1_000_000L / 44_100, now + 25_000)
            val second = receive(rxControl)
            assertEquals(0x80.toByte(), second[0])
            val samples = AudioFraming.u32(second, 16) - rtp0
            val capturedUs = samples * 1_000_000.0 / 44_100
            val movedUs = (ntpOf(second) - ntp0) * 1_000_000.0 / (1L shl 32) - capturedUs
            assertEquals(120_000.0, movedUs, 50.0)
            // Never sooner than captured.
            a.setShiftUs(-80_000)
            a.feed(block, now + 2 * 1024 * 1_000_000L / 44_100, now + 50_000)
            val third = receive(rxControl)
            val back = (ntpOf(third) - ntp0) * 1_000_000.0 / (1L shl 32) - (AudioFraming.u32(third, 16) - rtp0) * 1_000_000.0 / 44_100
            assertEquals(0.0, back, 50.0)
        } finally {
            a.close()
            rx.close()
            rxControl.close()
        }
    }

    @Test fun volumeBodies() {
        assertEquals("volume: -15.000000\r\n", ScreenAudioPolicy.volumeBody(com.allcast.cast.RemoteVolume.airPlayDb(0.5)))
        assertEquals("volume: -144.000000\r\n", ScreenAudioPolicy.volumeBody(com.allcast.cast.RemoteVolume.airPlayDb(0.0)))
        assertTrue(ScreenAudioPolicy.parseVolume("volume: -15.000000\r\n") == -15.0)
    }
}
