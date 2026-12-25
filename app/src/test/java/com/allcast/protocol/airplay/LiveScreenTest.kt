package com.allcast.protocol.airplay

import android.content.Context
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.data.AppSettings
import com.allcast.discovery.AirPlayTxt
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import com.allcast.protocol.airplay.crypto.Poly1305
import com.allcast.stream.H264
import com.allcast.stream.H265
import com.allcast.cast.HevcMemory
import com.allcast.data.Quality
import com.allcast.model.VideoCodec
import com.allcast.stream.HttpLease
import com.allcast.stream.MuxFixtures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * AirPlay's own screen mirroring (stream type 110) without FairPlay, against [FakeReceiver] reading the data
 * connection as a receiver does: the mirroring session, the stream SETUPs, the codec packet, the pictures sealed with
 * the key from the pair-verify secret, the heartbeat, the teardown; the receiver refusing it; the framing itself.
 */
class LiveScreenTest {
    private val receivers = ArrayList<FakeReceiver>()
    private val scopes = ArrayList<CoroutineScope>()
    private val sources = ArrayList<LiveSource>()

    @org.junit.Before fun forgetHevc() {
        HevcMemory.clear()
    }

    @After fun tearDown() {
        HevcMemory.clear()
        sources.forEach { it.stop() }
        receivers.forEach { it.close() }
        scopes.forEach { it.cancel() }
    }

    private class Ctx(override val scope: CoroutineScope, override val settings: AppSettings = AppSettings()) : CastContext {
        val journal = CopyOnWriteArrayList<String>()
        val pins = java.util.concurrent.atomic.AtomicInteger()
        val steps = CopyOnWriteArrayList<ConnectStep>()
        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) {
            journal += "${step.name} ${outcome.name} $detail"
        }
        override val android: Context get() = throw UnsupportedOperationException()
        override val localAddress: String? = null
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? { pins.incrementAndGet(); return "1234" }
        override suspend fun http(): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
    }

    /**
     * The phone's screen, faked in real time: 30 fps, a key frame every second, stamped on the monotonic clock; and,
     * when asked for PCM, its sound as the capture gives it: blocks of 1024 stereo samples, sample i being (i, -i) in
     * 16 bits, so that the receiver can tell that none was lost, doubled or reordered.
     */
    private class LiveSource(
        val withSound: Boolean = true,
        /** What the phone's hardware HEVC encoder would make; null: none. */
        override val hevcCeiling: com.allcast.cast.VideoMode? = null,
        /** Whether an HEVC encoder starts when asked for. */
        val hevcStarts: Boolean = true,
        /** The H.264 capture's ceiling (« Résolution maximale »); null: not said. */
        override val ceiling: com.allcast.cast.VideoMode? = null,
    ) : MirrorSource {
        override val hevcNote = if (hevcCeiling != null) "HEVC encoder c2.fake.hevc.encoder (hardware)" else "no HEVC hardware encoder: H.264 only"
        override val bus = FrameBus()
        override val stats = MutableStateFlow(CaptureStats())
        var request: StreamRequest? = null
        val requests = CopyOnWriteArrayList<StreamRequest>()
        @Volatile private var codec = VideoCodec.H264
        private val started = java.util.concurrent.atomic.AtomicBoolean(false)
        private val soundStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var running = true
        private val keyNow = java.util.concurrent.atomic.AtomicBoolean(true)
        override fun requestKeyFrame() { keyNow.set(true) }
        override fun setBitrateShare(share: Double) {}
        fun stop() { running = false }
        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            requests += request
            if (request.videoCodec == VideoCodec.Hevc && !hevcStarts) return CastResult.Err(CastError.CaptureFailed("no encoder"))
            this.request = request
            codec = request.videoCodec
            keyNow.set(true)
            bus.keyFrameRequester = { keyNow.set(true) }
            val video = if (codec == VideoCodec.Hevc) com.allcast.capture.VideoFormat(1920, 1080, 30, 8_000_000, HEVC_SPS, HEVC_PPS, codec = VideoCodec.Hevc, vps = HEVC_VPS)
            else MuxFixtures.video
            bus.setVideoFormat(video)
            if (started.compareAndSet(false, true)) kotlin.concurrent.thread(isDaemon = true, name = "fake-live-capture") {
                val rnd = Random(5)
                var i = 0
                while (running) {
                    val key = keyNow.getAndSet(false) || i % 30 == 0
                    val nals = if (codec == VideoCodec.Hevc) {
                        val slice = (if (key) byteArrayOf(0x28, 0x01) else byteArrayOf(0x02, 0x01)) + rnd.nextBytes(if (key) 3000 else 400)
                        if (key) listOf(HEVC_VPS, HEVC_SPS, HEVC_PPS, slice) else listOf(slice)
                    } else {
                        val slice = byteArrayOf(if (key) 0x65 else 0x41) + rnd.nextBytes(if (key) 3000 else 400)
                        if (key) listOf(MuxFixtures.SPS_HIGH_320, MuxFixtures.PPS_HIGH_320, slice) else listOf(slice)
                    }
                    bus.publish(EncodedFrame(Track.Video, H264.annexB(nals), System.nanoTime() / 1000, key))
                    i++
                    Thread.sleep(33)
                }
            }
            val pcm = AudioFormat(44_100, 2, AudioCodec.Pcm16, null, 44_100 * 32)
            if (!withSound || request.audio != AudioCodec.Pcm16) return CastResult.Ok(StreamFormat(video, null))
            bus.setAudioFormat(pcm)
            if (!soundStarted.compareAndSet(false, true)) return CastResult.Ok(StreamFormat(video, pcm))
            kotlin.concurrent.thread(isDaemon = true, name = "fake-live-sound") {
                val startUs = System.nanoTime() / 1000
                var i = 0L
                while (running) {
                    val block = ByteArray(1024 * 4)
                    for (k in 0 until 1024) {
                        val v = (i + k).toInt()
                        block[k * 4] = v.toByte(); block[k * 4 + 1] = (v ushr 8).toByte()
                        block[k * 4 + 2] = (-v).toByte(); block[k * 4 + 3] = ((-v) ushr 8).toByte()
                    }
                    val pts = startUs + i * 1_000_000L / 44_100
                    bus.publish(EncodedFrame(Track.Audio, block, pts, true))
                    i += 1024
                    val wait = pts + 1024 * 1_000_000L / 44_100 - System.nanoTime() / 1000
                    if (wait > 0) Thread.sleep(wait / 1000)
                }
            }
            return CastResult.Ok(StreamFormat(video, pcm))
        }

        companion object {
            private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
            /** x265's parameter sets for 1920 × 1080 Main 4.0 (as in H265Test). */
            val HEVC_VPS = hex("40010c01ffff016000000300900000030000030078ba0240")
            val HEVC_SPS = hex("420101016000000300900000030000030078a003c0801107cb96e92930bc05a020000003002000000303c1")
            val HEVC_PPS = hex("4401c073c189")
        }
    }

    /** The Philips 55OLED760/12's mask: bits 7 (screen), 38/43/46/48 (CoreUtils, HomeKit pairing), no 12 or 14. */
    private val philips = "0x7F8AD0,0x18BCF46"

    private fun receiver() = FakeReceiver(FakeAccessory(pin = "1234")).start().also { receivers += it }

    private fun ctx(quality: Quality = AppSettings().quality) =
        Ctx(CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }, AppSettings(quality = quality))

    /** The Philips' mask (bit 42 is in it), and the same without bit 42. */
    private val bit42Mask = "0x" + java.lang.Long.toHexString(AirPlayTxt.parseFeatures(philips)!!)
    private val noBit42Mask = "0x" + java.lang.Long.toHexString(AirPlayTxt.parseFeatures(philips)!! and (1L shl 42).inv())

    private fun source(withSound: Boolean = true) = LiveSource(withSound).also { sources += it }

    private fun device(r: FakeReceiver, withCast: Boolean = false, features: String? = null): Pair<Device, Endpoint> {
        val e = Endpoint(
            protocol = Protocol.AirPlay,
            host = "127.0.0.1",
            port = r.port,
            capabilities = setOf(Capability.MirrorDelayed, Capability.Mirror),
            needsPin = true,
            attributes = mapOf(
                "features" to (features ?: "0x" + java.lang.Long.toHexString(AirPlayTxt.parseFeatures(philips)!!)),
                "flags" to "0x244",
                "deviceId" to UUID.randomUUID().toString(),
                "airplayPort" to r.port.toString(),
            ),
        )
        val cast = Endpoint(Protocol.GoogleCast, "127.0.0.1", 1, setOf(Capability.Mirror))
        return Device("d-" + UUID.randomUUID(), "TV", DeviceKind.Tv, if (withCast) listOf(e, cast) else listOf(e)) to e
    }

    private suspend fun connect(d: Pair<Device, Endpoint>, c: Ctx): CastResult<CastConnection> =
        AirPlayProtocol().connect(d.first, d.second, c)

    private suspend fun <T> eventually(what: String, ms: Long = 5000, block: () -> T?): T {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            block()?.let { return it }
            kotlinx.coroutines.delay(20)
        }
        throw AssertionError("timed out waiting for $what")
    }

    /**
     * The live screen on the Philips' kind of receiver: a mirroring session (NTP timing, our device id, no FairPlay
     * key), the audio and screen stream SETUPs, RECORD, then pictures the receiver decrypts with the key from the
     * pair-verify secret, a codec packet first with the picture's size, timestamps going forward; then the stream's
     * TEARDOWN and the session's.
     */
    @Test fun liveScreenOnACoreUtilsReceiver() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session LiveScreen · features 0x18bcf46007f8ad0") })
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok live screen: control SETUP 200 · eventPort ") && it.contains("timingPort") })
        val session = r.mirrorSessions.single()
        assertEquals(true, session["isScreenMirroringSession"])
        assertEquals("NTP", session["timingProtocol"])
        assertEquals(true, session["combinedGetInfoWithControlSetup"])
        for (k in listOf("ekey", "eiv", "et", "osBuildVersion")) assertFalse(k, session.containsKey(k))
        // No play queue on a mirroring session.
        assertFalse(r.streamSetups.any { (it["type"] as Number).toInt() == 130 })
        assertFalse(conn.capabilities.delayedMirror)

        conn.liveProofMs = 1500
        val src = source()
        val result = conn.startMirroring(src)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(AudioCodec.Pcm16, src.request!!.audio)
        assertEquals(44_100, src.request!!.audioSampleRate)
        assertEquals(listOf(96, 110), r.streamSetups.map { (it["type"] as Number).toInt() })
        val screen = r.streamSetups.last()
        assertEquals(LiveScreen.LEAD_MS, (screen["latencyMs"] as Number).toLong())
        assertEquals(16, (screen["shk"] as ByteArray).size)
        assertTrue((screen["streamConnectionID"] as Number).toLong() > 0)
        // Control-first: RECORD right after the session's SETUP, before the stream SETUPs (doubletake's order for
        // receivers on Apple's kit), with the session's id.
        val setups = r.requests.withIndex().filter { it.value.startsWith("SETUP ") }.map { it.index }
        val recordAt = r.requests.indexOfFirst { it.startsWith("RECORD ") }
        assertTrue(r.requests.toString(), recordAt > setups.first() && recordAt < setups[1])
        assertEquals(1, r.requests.count { it.startsWith("RECORD ") })
        assertEquals(session["sessionUUID"], r.headers.first { it.first.startsWith("RECORD") }.second["Session"])

        eventually("pictures") { r.screenPictures.size.takeIf { it >= 10 } }
        assertEquals(r.screenErrors.toString(), 0, r.screenErrors.size)
        val codec = r.screenCodecs.first()
        assertEquals(320f, codec.width)
        assertEquals(240f, codec.height)
        assertArrayEquals(MuxFixtures.SPS_HIGH_320, codec.sps)
        assertArrayEquals(MuxFixtures.PPS_HIGH_320, codec.pps)
        val first = r.screenPictures.first()
        assertTrue(first.idr)
        // No parameter sets nor delimiters in a picture: they go in the codec packet.
        assertEquals(listOf(H264.NAL_IDR), first.nalTypes)
        val stamps = r.screenPictures.map { it.ntp }
        assertEquals(stamps.sorted(), stamps)
        // The time a picture is shown: its capture time plus the lead, on the monotonic clock.
        val nowNtp = MirrorClock.ntp(System.nanoTime())
        assertTrue(stamps.last() <= nowNtp + MirrorClock.ntp(LiveScreen.LEAD_MS * 1_000_000L))
        assertTrue(r.timingAnswers + r.timingProbes > 0)
        eventually("heartbeat", 3000) { r.screenHeartbeats.takeIf { it > 0 } }
        checkSound(r, c)
        val ok = c.journal.single { it.startsWith("Status Ok live screen: sent, not confirmed shown: the receiver kept the stream 1.5 s") }
        assertTrue(ok, ok.contains("320×240") && ok.contains("feedback") && ok.contains("capture to send") && ok.contains("TV asked ×1"))
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen: audio SETUP 200 · screen SETUP 200") && it.contains("RECORD 200 before the streams") })

        conn.stopMirroring()
        val teardown = r.bodies.first { it.first.startsWith("TEARDOWN") }
        @Suppress("UNCHECKED_CAST")
        val streams = (Plist.decode(teardown.second) as Map<String, Any?>)["streams"] as List<Map<String, Any?>>
        assertEquals(110L, (streams.single()["type"] as Number).toLong())
        conn.close()
        assertEquals(2, r.requests.count { it.startsWith("TEARDOWN") })
    }

    /**
     * A receiver that refuses the screen stream, on a device that Google Cast also mirrors (the owner's Philips): Google
     * Cast was tried before AirPlay, so AirPlay goes on with its own HLS stream in a new session (here the fake context
     * has no Wi-Fi to serve it: NoWifi). The receiver is remembered for this app run: the next mirroring opens the HLS
     * session at once, with no live screen try.
     */
    @Test fun refusedScreenStreamFallsBackToHlsAndIsRemembered() = runBlocking {
        val r = receiver()
        r.screenSetupStatus = 403
        val d = device(r, withCast = true)
        val c = ctx()
        val conn = (connect(d, c) as CastResult.Ok).value as AirPlayConnection
        val result = conn.startMirroring(source())
        assertTrue(result.toString(), (result as CastResult.Err).error is CastError.NoWifi)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed live screen: audio SETUP 200") && it.contains("screen SETUP 403") })
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen failed") && it.endsWith("the HLS stream instead") })
        conn.close()
        val target = AirPlayTarget.from(d.first.id, d.second)
        assertTrue(LiveScreenMemory.refused(target.memoryKey) != null)

        val c2 = ctx()
        val again = (connect(d, c2) as CastResult.Ok).value as AirPlayConnection
        assertFalse(c2.journal.toString(), c2.journal.any { it.contains("session LiveScreen") })
        assertTrue(c2.journal.toString(), c2.journal.any { it.startsWith("Connect Ok session ") })
        again.close()
    }

    /**
     * What may pass is not remembered: a busy answer (503) to the screen stream's SETUP or to the session's own SETUP,
     * the connections reset while the stream is set up (a Wi-Fi drop, the TV restarting), a data port that does not
     * open. Each fails that attempt only (AirPlay's HLS stream next, here without Wi-Fi to serve it); the next cast
     * tries the live screen again.
     */
    @Test fun passingFailuresAreNotRemembered() = runBlocking {
        for (case in listOf("screen 503", "control 503", "reset", "data port")) {
            val r = receiver()
            when (case) {
                "screen 503" -> r.screenSetupStatus = 503
                "control 503" -> r.mirrorSetupStatus = 503
                "reset" -> r.resetOnScreenSetup = true
                "data port" -> r.screenDataPortClosed = true
            }
            val d = device(r, withCast = true)
            val c = ctx()
            val conn = (connect(d, c) as CastResult.Ok).value as AirPlayConnection
            val result = conn.startMirroring(source())
            assertTrue("$case: $result", (result as CastResult.Err).error is CastError.NoWifi)
            conn.close()
            val key = AirPlayTarget.from(d.first.id, d.second).memoryKey
            assertNull("$case: ${c.journal}", LiveScreenMemory.refused(key))
            assertTrue("$case: live again", AirPlayProtocol().live(d.first, d.second))
            if (case == "control 503") {
                assertTrue(c.journal.toString(), c.journal.any { it == "Connect Failed live screen: control SETUP 503 (not a refusal: this attempt only)" })
            }
        }
    }

    /**
     * A port no connection can have in the receiver's answers counts as none: without a screen `dataPort`, the HLS
     * stream next (here without Wi-Fi to serve it); without an `eventPort` (in the first stream's answer, media first),
     * the live screen goes on.
     */
    @Test fun portsOutOfRangeCountAsNone() = runBlocking {
        val r = receiver()
        r.screenDataPort = 70_000
        val c = ctx()
        val conn = (connect(device(r, withCast = true), c) as CastResult.Ok).value as AirPlayConnection
        val result = conn.startMirroring(source())
        assertTrue(result.toString(), (result as CastResult.Err).error is CastError.NoWifi)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed live screen: ") && it.contains("no dataPort") })
        conn.close()

        val r2 = receiver()
        r2.mirrorSetupStatus = 455
        r2.eventPort = 70_000
        val conn2 = (connect(device(r2), ctx()) as CastResult.Ok).value as AirPlayConnection
        conn2.liveProofMs = 500
        val result2 = conn2.startMirroring(source())
        assertTrue(result2.toString(), result2 is CastResult.Ok)
        conn2.close()
    }

    /** A receiver that refuses the control SETUP outright (403) is remembered, as one that refuses the screen stream. */
    @Test fun refusedControlSetupIsRemembered() = runBlocking {
        val r = receiver()
        r.mirrorSetupStatus = 403
        val d = device(r, withCast = true)
        val c = ctx()
        val conn = (connect(d, c) as CastResult.Ok).value
        assertTrue(conn.capabilities.delayedMirror)
        conn.close()
        assertTrue(LiveScreenMemory.refused(AirPlayTarget.from(d.first.id, d.second).memoryKey) != null)
        assertFalse(AirPlayProtocol().live(d.first, d.second))
    }

    /**
     * A Wi-Fi drop while the live screen runs: the data connection reset (« Connection reset »), then every
     * connection of the session. The link is lost, never closed: the core reconnects instead of saying the TV ended
     * the cast. Only a clean close is the TV hanging up.
     */
    @Test fun resetConnectionsAreALostLink() = runBlocking {
        for (screenOnly in listOf(true, false)) {
            val r = receiver()
            val c = ctx()
            val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
            conn.liveProofMs = 500
            assertTrue(conn.startMirroring(source()) is CastResult.Ok)
            eventually("pictures") { r.screenPictures.size.takeIf { it >= 3 } }
            val states = CopyOnWriteArrayList<LinkState>()
            val watch = launch(Dispatchers.IO) { conn.link.collect { states += it } }
            r.reset(screenOnly)
            val st = withTimeout(5000) { conn.link.first { it != LinkState.Connected } }
            assertTrue("screen only $screenOnly: $st", st is LinkState.Lost && st.error.retryable)
            // The session's own connections reset too (event channel, /feedback): still lost, never closed.
            kotlinx.coroutines.delay(2500)
            watch.cancel()
            assertFalse("screen only $screenOnly: $states", states.any { it == LinkState.Closed })
            conn.close()
        }
    }

    /** A receiver that refuses the session SETUP alone (455) gets the session's keys with the audio stream SETUP. */
    @Test fun mediaFirstOrder() = runBlocking {
        val r = receiver()
        r.mirrorSetupStatus = 455
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Started live screen: control SETUP 455") })
        conn.liveProofMs = 500
        val result = conn.startMirroring(source())
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(2, r.mirrorSessions.size)
        @Suppress("UNCHECKED_CAST")
        val audio = (r.mirrorSessions.last()["streams"] as List<Map<String, Any?>>).single()
        assertEquals(96L, (audio["type"] as Number).toLong())
        eventually("pictures") { r.screenPictures.size.takeIf { it >= 3 } }
        assertEquals(0, r.screenErrors.size)
        // Media first: RECORD after the data connection, so after every SETUP.
        val setupAt = r.requests.indexOfLast { it.startsWith("SETUP ") }
        assertTrue(r.requests.toString(), r.requests.indexOfFirst { it.startsWith("RECORD ") } > setupAt)
        conn.close()
    }

    /**
     * Stop while the screen stream's SETUP is still unanswered: the start gives up at the next step (no data
     * connection, no RECORD after it, no pictures) and the stream the receiver then accepts gets its TEARDOWN.
     */
    @Test fun stopDuringStartLeavesNothingRunning() = runBlocking {
        val r = receiver()
        r.screenSetupDelayMs = 800
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        val started = async(Dispatchers.IO) { conn.startMirroring(source()) }
        eventually("screen SETUP") { r.streamSetups.firstOrNull { (it["type"] as Number).toInt() == 110 } }
        conn.stopMirroring()
        val result = started.await()
        assertTrue(result.toString(), result is CastResult.Err)
        eventually("stream TEARDOWN") { r.bodies.firstOrNull { it.first.startsWith("TEARDOWN") && it.second.isNotEmpty() } }
        Thread.sleep(300)
        assertEquals(0, r.screenPictures.size)
        assertEquals(0, r.screenCodecs.size)
        conn.close()
    }

    /**
     * A receiver that takes the pictures but never asks our clock is not counted as showing them: AirPlay's HLS stream
     * next, even on a device Google Cast also mirrors (Google Cast was tried first).
     */
    @Test fun receiverThatNeverAsksOurClockIsNoProof() = runBlocking {
        val r = receiver()
        r.asksClock = false
        val c = ctx()
        val conn = (connect(device(r, withCast = true), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val result = conn.startMirroring(source())
        assertTrue(result.toString(), (result as CastResult.Err).error is CastError.NoWifi)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen failed") && it.contains("never asked our clock") && it.endsWith("the HLS stream instead") })
        conn.close()
    }

    /** The receiver closes the data connection at the first picture (a wrong key, say): not a working screen. */
    @Test fun receiverClosingTheDataConnectionIsNoProof() = runBlocking {
        val r = receiver()
        r.closeScreenAfter = 1
        val c = ctx()
        val conn = (connect(device(r, withCast = true), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 3000
        val result = conn.startMirroring(source())
        assertTrue(result.toString(), (result as CastResult.Err).error is CastError.NoWifi)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed live screen: receiver closed the data connection") })
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen failed") && it.contains("closed the data connection") && it.endsWith("the HLS stream instead") })
        // The stream was set up: its TEARDOWN goes out.
        assertTrue(r.bodies.any { it.first.startsWith("TEARDOWN") && it.second.isNotEmpty() })
        assertEquals(LinkState.Connected, conn.link.value)
        conn.close()
    }

    /**
     * The sound as the receiver gets it: every packet decrypts (shk, nonce at the end, AAD timestamp and SSRC) and holds
     * an uncompressed ALAC frame of 352 samples; sequence numbers +1 and timestamps +352 from (1, 352); the samples
     * continue from packet to packet; the first sync announces the timestamp 7497 samples (170 ms) ahead of the one
     * playing at its time, on our timing port's clock.
     */
    private suspend fun checkSound(r: FakeReceiver, c: Ctx) {
        val audio = r.streamSetups.first { (it["type"] as Number).toInt() == 96 }
        assertEquals(32, (audio["shk"] as ByteArray).size)
        assertEquals(2L, (audio["ct"] as Number).toLong())
        assertEquals(352L, (audio["spf"] as Number).toLong())
        assertEquals(7497L, (audio["latencyMax"] as Number).toLong())
        assertEquals(0x40000L, (audio["audioFormat"] as Number).toLong())
        assertEquals(2L, (audio["redundantAudio"] as Number).toLong())
        eventually("sound") { r.soundPackets.size.takeIf { it >= 40 } }
        // Each packet comes again with the next two (redundantAudio 2); the receiver keeps one of each.
        eventually("redundant copies") { r.soundDuplicates.takeIf { it >= 20 } }
        assertEquals(r.soundErrors.toString(), 0, r.soundErrors.size)
        val packets = r.soundPackets.toList()
        assertEquals(1, packets.first().seq)
        assertEquals(352L, packets.first().rtp)
        for ((a, b) in packets.zipWithNext()) {
            assertEquals(a.seq + 1, b.seq)
            assertEquals(a.rtp + 352, b.rtp)
            assertEquals(352 * 2, b.samples.size)
            // Sample i is (i, -i): the next packet starts where this one ended.
            assertEquals((a.samples[a.samples.size - 2] + 1).toShort(), b.samples[0])
            assertEquals((-b.samples[0]).toShort(), b.samples[1])
        }
        val first = r.soundSyncs.first()
        assertTrue(first.first)
        assertEquals(352L, first.rtp)
        assertEquals(7497L, (first.rtp - first.rtpLessLatency) and 0xFFFFFFFFL)
        // Captured a moment ago, on the clock our timing port answers with.
        val ageMs = ((MirrorClock.timingNow() - first.ntp) ushr 16) * 1000 / 65536
        assertTrue("sync $ageMs ms old", ageMs in 0..5000)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen sound: ALAC 44.1 kHz stereo") && it.contains("latency 170 ms (7497 samples)") })
        // What was asked and what the TV answered.
        val setup = c.journal.first { it.startsWith("StartMirroring Started live screen sound SETUP: type 96, ALAC (ct 2, audioFormat 0x40000)") }
        assertTrue(setup, setup.contains("feature bits 18-21: PCM, ALAC, AAC-LC, AAC-ELD") && setup.contains("answered controlPort 200: ") && setup.contains("dataPort "))
    }

    /**
     * After RECORD, the receiver's volume for the new sound stream: asked (`GET_PARAMETER volume`), then sent back
     * (`SET_PARAMETER`): the Philips is a third-party TV (features 49 and 51), whose valid volume is kept.
     */
    @Test fun receiverVolumeIsSetAfterRecord() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        assertTrue(conn.startMirroring(source()) is CastResult.Ok)
        val record = r.requests.indexOfFirst { it.startsWith("RECORD ") }
        val get = r.requests.indexOfFirst { it.startsWith("GET_PARAMETER ") }
        val set = r.requests.indexOfFirst { it.startsWith("SET_PARAMETER ") }
        assertTrue(r.requests.toString(), record in 0 until get && get < set)
        assertEquals("volume\r\n", String(r.bodies[get].second))
        assertEquals("text/parameters", r.headers[set].second["Content-Type"])
        assertEquals("volume: -11.500000\r\n", String(r.bodies[set].second))
        assertTrue(c.journal.toString(), c.journal.any {
            it == "StartMirroring Started live screen sound: receiver volume: GET_PARAMETER volume 200 (-11.5 dB) · SET_PARAMETER volume -11.5 dB (kept) 200"
        })
        // The sound's figures say whether real sound went out.
        val ok = c.journal.single { it.startsWith("Status Ok live screen: sent") }
        assertTrue(ok, ok.contains("ALAC packets") && ok.contains("real sound in"))
        conn.close()
    }

    /**
     * A receiver whose control SETUP answer describes a 4K 60 Hz display with maxFPS 60 (the `/info` dictionary): the
     * capture is asked for 60 fps, and 1080 lines (H.264), and the journal says what was allowed and what is sent.
     */
    @Test fun fourKSixtyDisplayGets1080At60() = runBlocking {
        val r = receiver()
        r.controlInfo = mapOf(
            "displays" to listOf(mapOf("widthPixels" to 3840L, "heightPixels" to 2160L, "maxFPS" to 60L, "refreshRate" to 1.0 / 60)),
        )
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok live screen: control SETUP 200") && it.contains("display 3840×2160 maxFPS 60 refresh 60 Hz") })
        conn.liveProofMs = 500
        val src = source()
        assertTrue(conn.startMirroring(src) is CastResult.Ok)
        val req = src.request!!
        assertEquals(listOf(1920, 1080, 60), listOf(req.maxWidth, req.maxHeight, req.maxFps))
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Ok live screen video: receiver allows 1920×1080@60 (display 3840×2160 maxFPS 60 refresh 60 Hz; H.264: 1080 lines at most") && it.contains("capture sends H.264 ") })
    }

    /** No display in the answer: 1080p30, as before. */
    @Test fun noDisplayIs1080p30() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = source()
        assertTrue(conn.startMirroring(src) is CastResult.Ok)
        val req = src.request!!
        assertEquals(listOf(1920, 1080, 30), listOf(req.maxWidth, req.maxHeight, req.maxFps))
        assertTrue(c.journal.toString(), c.journal.any { it.contains("live screen video: receiver allows 1920×1080@30 (no display advertised)") })
    }

    /**
     * A receiver that gives its formats and volume in the control SETUP answer: PCM only, muted. The sound goes as
     * big-endian PCM (the receiver checks every sample), the volume is not asked and is set to −20 dB.
     */
    @Test fun pcmOnlyReceiverGetsPcmAndItsVolumeUnmuted() = runBlocking {
        val r = receiver()
        r.controlInfo = mapOf("initialVolume" to -144.0, "supportedFormats" to mapOf("screenStream" to 0x800L))
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok live screen: control SETUP 200") && it.contains("screenStream formats 0x800 · initialVolume -144.0 dB") })
        conn.liveProofMs = 500
        assertTrue(conn.startMirroring(source()) is CastResult.Ok)
        val audio = r.streamSetups.first { (it["type"] as Number).toInt() == 96 }
        assertEquals(1L, (audio["ct"] as Number).toLong())
        assertEquals(0x800L, (audio["audioFormat"] as Number).toLong())
        eventually("sound") { r.soundPackets.size.takeIf { it >= 20 } }
        assertEquals(r.soundErrors.toString(), 0, r.soundErrors.size)
        for ((a, b) in r.soundPackets.toList().zipWithNext()) {
            assertEquals(a.seq + 1, b.seq)
            assertEquals((a.samples[a.samples.size - 2] + 1).toShort(), b.samples[0])
        }
        assertFalse(r.requests.toString(), r.requests.any { it.startsWith("GET_PARAMETER") })
        assertEquals("volume: -20.000000\r\n", String(r.bodies.first { it.first.startsWith("SET_PARAMETER") }.second))
        assertTrue(c.journal.toString(), c.journal.any { it.contains("receiver volume: initialVolume -144.0 dB · SET_PARAMETER volume -20.0 dB (receiver muted (−144 dB)) 200") })
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen sound: PCM 44.1 kHz stereo") })
        conn.close()
    }

    /** A receiver that refuses the audio stream's layout gets the other one, once, and the sound. */
    @Test fun refusedAudioLayoutIsTriedTheOtherWay() = runBlocking {
        val r = receiver()
        r.refuseAudioLayout = "controlPort"
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        assertTrue(conn.startMirroring(source()) is CastResult.Ok)
        val audio = r.streamSetups.filter { (it["type"] as Number).toInt() == 96 }
        assertEquals(2, audio.size)
        assertTrue(audio[0].containsKey("controlPort"))
        assertTrue(audio[1].containsKey("streamConnections"))
        assertTrue(c.journal.toString(), c.journal.any { it.contains("answered controlPort 400, then streamConnections 200") })
        eventually("sound") { r.soundPackets.size.takeIf { it >= 10 } }
        assertEquals(r.soundErrors.toString(), 0, r.soundErrors.size)
        conn.close()
    }

    /**
     * A sound packet lost on the way: the receiver asks for it on our control port and gets it again, byte for byte
     * (it decrypts as the first did); one it asks for that is no longer kept gets the « expired » answer.
     */
    @Test fun lostSoundPacketIsSentAgain() = runBlocking {
        val r = receiver()
        r.dropSoundSeq = 5
        r.askExpiredSeq = 40_000
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        assertTrue(conn.startMirroring(source()) is CastResult.Ok)
        eventually("resent packet") { r.soundPackets.firstOrNull { it.resent } }
        assertEquals(5, r.soundPackets.single { it.resent }.seq)
        eventually("expired answer") { r.soundExpired.firstOrNull() }
        assertEquals(listOf(40_000), r.soundExpired.toList())
        assertEquals(r.soundErrors.toString(), 0, r.soundErrors.size)
        conn.stopMirroring()
        val line = c.journal.single { it.startsWith("Link Ended live screen TEARDOWN") }
        assertTrue(line, line.contains("sound ") && line.contains("resend requests ×2 (1 resent)"))
        conn.close()
    }

    /** No sound from the capture (no PCM on the bus): the pictures go on alone, the journal says why. */
    @Test fun noSoundFromTheCaptureKeepsThePictures() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        assertTrue(conn.startMirroring(source(withSound = false)) is CastResult.Ok)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed live screen sound: not sent (no sound from the capture), pictures only") })
        eventually("pictures") { r.screenPictures.size.takeIf { it >= 3 } }
        assertEquals(0, r.soundPackets.size)
        conn.close()
    }

    /** A receiver that refuses the audio stream gets the pictures only. */
    @Test fun refusedAudioStreamKeepsThePictures() = runBlocking {
        val r = receiver()
        r.audioSetupStatus = 400
        val c = ctx()
        val conn = (connect(device(r), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        assertTrue(conn.startMirroring(source()) is CastResult.Ok)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed live screen sound: not sent (audio SETUP 400)") })
        assertEquals(0, r.soundPackets.size)
        conn.close()
    }

    @Test fun liveScreenFromFeatures() {
        assertTrue(AirPlayTxt.liveScreen(AirPlayTxt.parseFeatures(philips)!!))
        // TCL 55R617 Roku TV (doubletake issue #70) and an LG webOS TV.
        assertTrue(AirPlayTxt.liveScreen(0x38bcf46007f8ad0L))
        assertTrue(AirPlayTxt.liveScreen(0x38bcb46007f8ad0L))
        // Apple TV 4K (FairPlay SAP, bit 14): HLS only.
        assertFalse(AirPlayTxt.liveScreen(AirPlayTxt.parseFeatures("0x4A7FDFD5,0x3C155FDE")!!))
        // No screen bit, or no CoreUtils pairing.
        assertFalse(AirPlayTxt.liveScreen(0x18bcf46007f8ad0L and (1L shl 7).inv()))
        assertFalse(AirPlayTxt.liveScreen((1L shl 7) or (1L shl 4)))
    }

    /** The key of the pictures: HKDF-SHA512, salt « DataStream-Salt » + the id in unsigned decimal (Python's hmac). */
    @Test fun pictureKey() {
        val shared = ByteArray(32) { it.toByte() }
        assertEquals("c93b36fced0702083f662b78fa397ee834eebf04e8525e94c6876a10aec7525a", hex(MirrorFraming.key(shared, 1234567890123456789L)))
        assertEquals("738dbafeb6b578a77b07323adcf09867ec5921aac04031c4d6415974b6c5a80c", hex(MirrorFraming.key(shared, -1L)))
    }

    @Test fun headers() {
        val codec = MirrorFraming.codecHeader(40, 0x0102030405060708L, 1920, 1080)
        assertEquals(128, codec.size)
        assertEquals(40, MirrorFraming.int(codec, 0))
        assertEquals(listOf(1, 0, 0x16, 1), (4..7).map { codec[it].toInt() })
        assertEquals(0x0102030405060708L, MirrorFraming.long(codec, 8))
        for (off in intArrayOf(16, 40, 56)) {
            assertEquals(1920f, java.lang.Float.intBitsToFloat(MirrorFraming.int(codec, off)))
            assertEquals(1080f, java.lang.Float.intBitsToFloat(MirrorFraming.int(codec, off + 4)))
        }
        val idr = MirrorFraming.pictureHeader(116, idr = true, ntp = 5L)
        assertEquals(listOf(0, 0x10, 0, 0), (4..7).map { idr[it].toInt() })
        assertEquals(0, MirrorFraming.pictureHeader(116, idr = false, ntp = 5L)[5].toInt())
        val hb = MirrorFraming.heartbeat()
        assertEquals(listOf(0, 0, 0, 0, 2, 0, 0x1E, 0), (0..7).map { hb[it].toInt() })
        val avcC = MirrorFraming.avcC(MuxFixtures.SPS_HIGH_320, MuxFixtures.PPS_HIGH_320)
        assertEquals(listOf(1, 0x64, 0, 0x0D, 0xFF, 0xE1), (0..5).map { avcC[it].toInt() and 0xFF })
        // One sealed picture opens with the header as AAD and the counter nonce, and not with another header.
        val key = ByteArray(32) { 7 }
        val avcc = H264.avcc(listOf(byteArrayOf(0x65, 1, 2, 3)))
        val h = MirrorFraming.pictureHeader(avcc.size + 16, true, 9L)
        val sealed = MirrorFraming.seal(key, 3, h, avcc)
        assertArrayEquals(avcc, ChaCha20Poly1305.open(key, ChaCha20Poly1305.counterNonce(3), sealed, h))
        assertNull(ChaCha20Poly1305.open(key, ChaCha20Poly1305.counterNonce(3), sealed, MirrorFraming.pictureHeader(avcc.size + 16, false, 9L)))
    }

    @Test fun clock() {
        assertEquals(1L shl 32, MirrorClock.ntp(1_000_000_000L))
        assertEquals((2L shl 32) or (1L shl 31), MirrorClock.ntp(2_500_000_000L))
        val now = MirrorClock.timingNow() ushr 32
        assertTrue(now >= TimingResponder.NTP_EPOCH_OFFSET)
    }

    /** The fast Poly1305 against the BigInteger form, on every length around the block size and random keys. */
    @Test fun poly1305MatchesTheReference() {
        val rnd = Random(11)
        for (len in (0..70) + listOf(1000, 4097)) {
            repeat(3) {
                val key = rnd.nextBytes(32)
                // Keys with every bit set push the carries.
                if (it == 2) key.fill(0xFF.toByte(), 0, 32)
                val msg = rnd.nextBytes(len).also { m -> if (it == 2) m.fill(0xFF.toByte()) }
                assertArrayEquals("len $len", Poly1305.reference(key, msg), Poly1305.mac(key, msg))
            }
        }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // HEVC on the live screen: for every receiver that advertises it (features bit 42), in every quality and size.

    private val fourK = mapOf("displays" to listOf(mapOf("widthPixels" to 3840L, "heightPixels" to 2160L, "maxFPS" to 60L, "refreshRate" to 1.0 / 60)))
    private val fullHd = mapOf("displays" to listOf(mapOf("widthPixels" to 1920L, "heightPixels" to 1080L, "maxFPS" to 60L, "refreshRate" to 1.0 / 60)))

    private fun hevcSource(starts: Boolean = true) =
        LiveSource(hevcCeiling = com.allcast.cast.VideoMode(3840, 2160, 60), hevcStarts = starts).also { sources += it }

    /** A bit-42 receiver with a 4K display, in « Max »: HEVC, its codec packet an `hvc1` sample entry, its pictures HEVC units. */
    @Test fun hevcOnABit42ReceiverWithA4kDisplay() = runBlocking {
        val r = receiver()
        r.controlInfo = fourK
        val c = ctx(Quality.Max)
        val d = device(r, features = bit42Mask)
        val conn = (connect(d, c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = hevcSource()
        assertTrue(c.journal.toString(), conn.startMirroring(src) is CastResult.Ok)
        val req = src.request!!
        assertEquals(VideoCodec.Hevc, req.videoCodec)
        assertEquals(listOf(3840, 2160, 60), listOf(req.maxWidth, req.maxHeight, req.maxFps))
        val codec = eventually("codec packet") { r.screenCodecs.firstOrNull() }
        assertTrue(codec.hevc)
        assertArrayEquals(LiveSource.HEVC_VPS, codec.vps)
        assertArrayEquals(LiveSource.HEVC_SPS, codec.sps)
        assertEquals(1920f, codec.width)
        eventually("pictures") { r.screenPictures.takeIf { it.size >= 3 } }
        assertTrue(r.screenErrors.toString(), r.screenErrors.isEmpty())
        // No VPS, SPS, PPS in the pictures: an IDR first, then trailing pictures.
        assertEquals(listOf(H265.NAL_IDR_N_LP), r.screenPictures.first().nalTypes)
        assertTrue(r.screenPictures.first().idr)
        assertTrue(c.journal.toString(), c.journal.any {
            it.startsWith("StartMirroring Ok live screen video: receiver allows 3840×2160@60") && it.contains("capture sends HEVC ") &&
                it.contains("features bit 42 (ScreenMultiCodec): yes; HEVC, display 2160 lines")
        })
        conn.close()
    }

    /** The same receiver without bit 42: H.264 at 1080 lines, as before HEVC. */
    @Test fun noBit42IsH264() = runBlocking {
        val r = receiver()
        r.controlInfo = fourK
        val c = ctx(Quality.Max)
        val conn = (connect(device(r, features = noBit42Mask), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = hevcSource()
        assertTrue(conn.startMirroring(src) is CastResult.Ok)
        assertEquals(VideoCodec.H264, src.request!!.videoCodec)
        assertEquals(1080, src.request!!.maxHeight)
        assertFalse(eventually("codec packet") { r.screenCodecs.firstOrNull() }.hevc)
        assertTrue(c.journal.toString(), c.journal.any { it.contains("features bit 42 (ScreenMultiCodec): no; H.264 (the receiver does not advertise HEVC)") })
        conn.close()
    }

    /** A bit-42 receiver with a 1080p display (the Philips' kind), in [quality]: HEVC, whatever the quality. */
    private fun hevcAt1080p(quality: Quality) = runBlocking {
        val r = receiver()
        r.controlInfo = fullHd
        val c = ctx(quality)
        val conn = (connect(device(r, features = bit42Mask), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = hevcSource()
        assertTrue(c.journal.toString(), conn.startMirroring(src) is CastResult.Ok)
        assertEquals(listOf(VideoCodec.Hevc), src.requests.map { it.videoCodec })
        assertEquals(listOf(1920, 1080, 60), listOf(src.request!!.maxWidth, src.request!!.maxHeight, src.request!!.maxFps))
        assertTrue(eventually("codec packet") { r.screenCodecs.firstOrNull() }.hevc)
        eventually("pictures") { r.screenPictures.takeIf { it.size >= 3 } }
        assertTrue(r.screenErrors.toString(), r.screenErrors.isEmpty())
        assertTrue(c.journal.toString(), c.journal.any { it.contains("capture sends HEVC ") && it.contains("features bit 42 (ScreenMultiCodec): yes; HEVC, display 1080 lines") })
        assertTrue(c.journal.toString(), c.journal.none { it.contains("not Max") || it.contains("switched off") })
        conn.close()
    }

    /**
     * « Résolution maximale » 720p on a bit-42 receiver with a 1080p display: both codecs are held to 720 lines, so HEVC
     * goes (its 720-line ceiling is H.264's own under the same setting, not less).
     */
    @Test fun hevcWithAMaxResolutionOf720p() = runBlocking {
        val r = receiver()
        r.controlInfo = fullHd
        val c = ctx(Quality.High)
        val conn = (connect(device(r, features = bit42Mask), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = LiveSource(hevcCeiling = com.allcast.cast.VideoMode(1280, 720, 30), ceiling = com.allcast.cast.VideoMode(1280, 720, 30)).also { sources += it }
        assertTrue(c.journal.toString(), conn.startMirroring(src) is CastResult.Ok)
        assertEquals(listOf(VideoCodec.Hevc), src.requests.map { it.videoCodec })
        assertTrue(c.journal.toString(), c.journal.none { it.contains("the phone's HEVC reaches") })
        conn.close()
    }

    @Test fun hevcInAuto() = hevcAt1080p(Quality.Auto)
    @Test fun hevcInSmooth() = hevcAt1080p(Quality.Smooth)
    @Test fun hevcInHighQuality() = hevcAt1080p(Quality.High)
    @Test fun hevcInMaxAt1080p() = hevcAt1080p(Quality.Max)

    /** A bit-42 receiver, but the phone has no hardware HEVC encoder: H.264, as before HEVC. */
    @Test fun noHevcEncoderIsH264() = runBlocking {
        val r = receiver()
        r.controlInfo = fourK
        val c = ctx(Quality.Max)
        val conn = (connect(device(r, features = bit42Mask), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = source()
        assertTrue(conn.startMirroring(src) is CastResult.Ok)
        assertEquals(VideoCodec.H264, src.request!!.videoCodec)
        assertEquals(1080, src.request!!.maxHeight)
        assertFalse(eventually("codec packet") { r.screenCodecs.firstOrNull() }.hevc)
        assertTrue(c.journal.toString(), c.journal.any { it.contains("features bit 42 (ScreenMultiCodec): yes; H.264 (no HEVC hardware encoder: H.264 only)") })
        conn.close()
    }

    /** The phone's HEVC encoder does not start: H.264 at 1080 lines in the same attempt. */
    @Test fun anHevcEncoderThatDoesNotStartGivesH264() = runBlocking {
        val r = receiver()
        r.controlInfo = fourK
        val c = ctx(Quality.Max)
        val conn = (connect(device(r, features = bit42Mask), c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = hevcSource(starts = false)
        assertTrue(conn.startMirroring(src) is CastResult.Ok)
        assertEquals(listOf(VideoCodec.Hevc, VideoCodec.H264), src.requests.map { it.videoCodec })
        assertEquals(1080, src.request!!.maxHeight)
        assertFalse(eventually("codec packet") { r.screenCodecs.firstOrNull() }.hevc)
        assertTrue(c.journal.toString(), c.journal.any { it.contains("HEVC did not start") && it.contains("H.264 instead") })
        assertTrue(HevcMemory.encoderFailure() != null)
        conn.close()
    }

    /**
     * A bit-42 receiver that closes the data connection on HEVC: the live screen once more in H.264 on a new session (no
     * code asked again), not remembered as refused; H.264 for this receiver for the rest of the run.
     */
    @Test fun aReceiverThatRefusesHevcGetsH264OnANewSession() = runBlocking {
        val r = receiver()
        r.controlInfo = fourK
        r.refuseHevcScreen = true
        val c = ctx(Quality.Max)
        val d = device(r, features = bit42Mask)
        val conn = (connect(d, c) as CastResult.Ok).value as AirPlayConnection
        conn.liveProofMs = 500
        val src = hevcSource()
        assertTrue(c.journal.toString(), conn.startMirroring(src) is CastResult.Ok)
        val key = AirPlayTarget.from(d.first.id, d.second).memoryKey
        assertNull(LiveScreenMemory.refused(key))
        assertTrue(HevcMemory.receiverFailure(key) != null)
        assertEquals(VideoCodec.H264, src.request!!.videoCodec)
        assertEquals(listOf(true, false), r.screenCodecs.map { it.hevc })
        assertTrue(c.journal.toString(), c.journal.any { it.contains("live screen in HEVC failed") && it.contains("once more in H.264 on a new session") })
        assertTrue(c.journal.toString(), c.journal.any { it.contains("H.264 (HEVC failed with this receiver earlier in this run") })
        // No second code: the new session is verified with the pairing of this run.
        assertEquals(1, c.pins.get())
        conn.close()
    }
}
