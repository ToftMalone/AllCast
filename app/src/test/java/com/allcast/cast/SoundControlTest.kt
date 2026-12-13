package com.allcast.cast

import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.protocol.googlecast.CastRtp
import com.allcast.protocol.googlecast.FrameCrypto
import com.allcast.protocol.googlecast.MirrorSession
import com.allcast.protocol.googlecast.NtpClock
import com.allcast.protocol.googlecast.StreamSender
import com.allcast.stream.Aac
import java.net.DatagramSocket
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The volume keys' mapping onto each protocol's scale, and « Synchro du son »'s offsets. */
class SoundControlTest {
    @Test fun stepsAndLevels() {
        assertEquals(20, RemoteVolume.STEPS)
        assertEquals(0, RemoteVolume.toSteps(0.0))
        assertEquals(10, RemoteVolume.toSteps(0.5))
        assertEquals(20, RemoteVolume.toSteps(1.0))
        // Out of range levels are clamped; in between, the nearest step.
        assertEquals(20, RemoteVolume.toSteps(1.7))
        assertEquals(0, RemoteVolume.toSteps(-0.2))
        assertEquals(7, RemoteVolume.toSteps(0.34))
        assertEquals(0.35, RemoteVolume.fromSteps(7), 1e-9)
        for (s in 0..RemoteVolume.STEPS) assertEquals(s, RemoteVolume.toSteps(RemoteVolume.fromSteps(s)))
        // One key press, never past either end.
        assertEquals(8, RemoteVolume.step(7, 1))
        assertEquals(6, RemoteVolume.step(7, -1))
        assertEquals(20, RemoteVolume.step(20, 1))
        assertEquals(0, RemoteVolume.step(0, -1))
        assertEquals(7, RemoteVolume.step(7, 0))
        // A muted TV shows at 0, whatever its level.
        assertEquals(0, TvVolume(0.6, muted = true).steps)
        assertEquals(12, TvVolume(0.6).steps)
    }

    @Test fun airPlayDecibels() {
        assertEquals(-144.0, RemoteVolume.airPlayDb(0.0), 0.0)
        assertEquals(-30.0 + 1.5, RemoteVolume.airPlayDb(RemoteVolume.fromSteps(1)), 1e-9)
        assertEquals(-15.0, RemoteVolume.airPlayDb(0.5), 1e-9)
        assertEquals(0.0, RemoteVolume.airPlayDb(1.0), 1e-9)
        assertEquals(0.0, RemoteVolume.airPlayDb(3.0), 1e-9)
        // Back from what a receiver answers (GET_PARAMETER, initialVolume).
        assertEquals(TvVolume(0.0, muted = true), RemoteVolume.airPlayVolume(-144.0))
        assertEquals(TvVolume(0.0), RemoteVolume.airPlayVolume(-30.0))
        assertEquals(TvVolume(0.0), RemoteVolume.airPlayVolume(-50.0))
        assertEquals(TvVolume(1.0), RemoteVolume.airPlayVolume(0.0))
        assertEquals(TvVolume(1.0), RemoteVolume.airPlayVolume(6.0))
        assertEquals(10, RemoteVolume.airPlayVolume(-15.0).steps)
        // Apple's initial −20 dB is a third of the way up.
        assertEquals(7, RemoteVolume.airPlayVolume(-20.0).steps)
        for (s in 0..RemoteVolume.STEPS) {
            val v = RemoteVolume.airPlayVolume(RemoteVolume.airPlayDb(RemoteVolume.fromSteps(s)))
            assertEquals(s, v.steps)
        }
    }

    @Test fun syncSteps() {
        assertEquals(0, SoundSync.clamp(0))
        assertEquals(120, SoundSync.clamp(120))
        assertEquals(120, SoundSync.clamp(125))
        assertEquals(140, SoundSync.clamp(131))
        assertEquals(300, SoundSync.clamp(1000))
        assertEquals(-300, SoundSync.clamp(-1000))
        assertEquals(-40, SoundSync.clamp(-45))
        assertEquals("+120 ms", SoundSync.label(120))
        assertEquals("−40 ms", SoundSync.label(-40))
        assertEquals("0 ms", SoundSync.label(0))
    }

    /**
     * A positive offset delays the sound, live; a negative one needs the picture delayed, which a stream gets when it
     * starts: past that, the sound goes as far as it can (never before its capture) and the rest waits for the next
     * connection.
     */
    @Test fun syncPlans() {
        assertEquals(0, SoundSync.videoDelayMs(0))
        assertEquals(0, SoundSync.videoDelayMs(200))
        assertEquals(160, SoundSync.videoDelayMs(-160))
        assertEquals(SoundSync.Plan(0, 0, true), SoundSync.plan(0, 0))
        assertEquals(SoundSync.Plan(0, 200, true), SoundSync.plan(200, 0))
        // Started at −160: the picture 160 ms later, the sound at its capture time.
        assertEquals(SoundSync.Plan(160, 0, true), SoundSync.plan(-160, 160))
        // Then moved to +100 live: the sound 260 ms later than its capture, 100 ms after the picture.
        assertEquals(SoundSync.Plan(160, 260, true), SoundSync.plan(100, 160))
        // −100 on a stream started at −60: only −60 now.
        assertEquals(SoundSync.Plan(60, 0, false), SoundSync.plan(-100, 60))
        // From 0 to −20 live: not exact until the next connection.
        assertFalse(SoundSync.plan(-20, 0).exact)
        for (start in listOf(-300, -100, 0, 300)) for (now in listOf(-300, -80, 0, 80, 300)) {
            val p = SoundSync.plan(now, SoundSync.videoDelayMs(start))
            assertTrue(p.audioDelayMs >= 0)
            if (p.exact) assertEquals(now, p.audioDelayMs - p.videoDelayMs)
        }
    }

    /**
     * Cast Streaming: the offsets move each stream's RTP times (and their capture reference), which the receiver plays
     * by. A sound moved sooner skips the frames whose times would go back.
     */
    @Test fun castStreamingStampsTheOffsets() {
        val sent = ArrayList<ByteArray>()
        val ntp = NtpClock(wallBaseUs = 1_700_000_000_000_000, monoBaseUs = 0)
        fun sender(ssrc: Long, timebase: Int) = StreamSender(
            ssrc = ssrc, receiverSsrc = ssrc + 1, payloadType = 96, crypto = FrameCrypto(ByteArray(16), ByteArray(16)),
            timebase = timebase, targetDelayMs = 100, ntp = ntp, sendPacket = { sent += it }, random = Random(1),
        )
        val socket = DatagramSocket(0)
        try {
            val video = sender(60_000, 90_000)
            val audio = sender(1, 48_000)
            val s = MirrorSession(
                bus = FrameBus(), socket = socket, video = video, audio = audio,
                aacConfig = Aac.parseConfig(Aac.config(48_000, 2)), requestKeyFrame = {}, onLost = {},
                nowUs = { 0 }, videoDelayUs = 100_000,
            )
            fun rtp(ssrc: Long): Long = CastRtp.parse(sent.last { CastRtp.parse(it)?.ssrc == ssrc }!!)!!.rtpTimestamp
            s.onFrame(EncodedFrame(Track.Video, ByteArray(100), 1_000_000, true))
            // The first frame sets the time origin: the picture starts 100 ms (9000 ticks) in.
            assertEquals(9_000L, rtp(60_000))
            s.onFrame(EncodedFrame(Track.Audio, ByteArray(10), 1_000_000, true))
            assertEquals(0L, rtp(1))
            s.setAudioDelayUs(160_000)
            s.onFrame(EncodedFrame(Track.Audio, ByteArray(10), 1_021_333, true))
            assertEquals((21_333L + 160_000) * 48 / 1000, rtp(1))
            // Back to 0: the frames that would play before the last one sent are skipped.
            s.setAudioDelayUs(0)
            val before = sent.size
            s.onFrame(EncodedFrame(Track.Audio, ByteArray(10), 1_042_666, true))
            assertEquals(before, sent.size)
            s.onFrame(EncodedFrame(Track.Audio, ByteArray(10), 1_250_000, true))
            assertEquals(250_000L * 48 / 1000, rtp(1))
            // A negative delay is never applied: the sound is not stamped before its capture.
            s.setAudioDelayUs(-50_000)
            s.onFrame(EncodedFrame(Track.Audio, ByteArray(10), 1_300_000, true))
            assertEquals(300_000L * 48 / 1000, rtp(1))
        } finally {
            socket.close()
        }
    }
}
