package com.allcast.protocol.googlecast

import com.allcast.cast.CastNetwork
import com.allcast.capture.AudioCodec
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.FrameSubscription
import com.allcast.capture.Track
import com.allcast.stream.Aac
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The media side of a Cast Streaming session: frames from the [FrameBus] to the receiver's UDP port, RTCP back.
 * All streams share one UDP socket, as Open Screen's `SenderPacketRouter` does: the receiver tells them apart by SSRC.
 *
 * Three daemon threads:
 * - « pump »: reads the bus, stamps each frame (RTP time from its capture time), hands it to its [StreamSender];
 * - « rtcp »: reads the receiver's RTCP and gives it to each stream (NACKs → retransmissions, PLI → key frame);
 * - « clock »: Sender Reports every [SR_INTERVAL_US] (they also keep the receiver's inactivity timer at bay while
 *   paused), kickstarts, the figures for [stats], and the link check; it sleeps until the next one is due.
 *
 * Paused: no frame is sent (RTCP goes on); on resume the video waits for a key frame, which is asked for. Paused after
 * the TV card ([setPaused] with its key frame's time): the video goes on until the card's key frame is sent and the
 * receiver acknowledged it (or [PAUSE_DEADLINE_US] passed), the sound is dropped meanwhile; then nothing more.
 */
class MirrorSession(
    private val bus: FrameBus,
    private val socket: DatagramSocket,
    private val video: StreamSender,
    private val audio: StreamSender?,
    /** AAC config of the audio track (ADTS headers are added to each frame); null when audio is not sent. */
    private val aacConfig: Aac.Config?,
    private val requestKeyFrame: () -> Unit,
    /** Called once when the receiver stops answering (no RTCP for [rtcpTimeoutUs]). */
    private val onLost: (String) -> Unit,
    private val nowUs: () -> Long = { System.nanoTime() / 1000 },
    private val rtcpTimeoutUs: Long = 15_000_000,
    private val onBitrateHint: ((lossFraction: Int) -> Unit)? = null,
    /**
     * « Synchro du son »: the pictures are stamped this much after their capture, for the whole session (a negative
     * sync offset: the picture waits for the sound). Their RTP times and the Sender Reports move together, so the
     * receiver plays them this much later.
     */
    private val videoDelayUs: Long = 0,
) {
    data class Stats(
        /** The receiver's playout delay (capture to display target), from its Cast feedback. */
        val playoutDelayMs: Int? = null,
        val roundTripMs: Int? = null,
        val videoFramesSent: Long = 0,
        val retransmissions: Long = 0,
    )

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    private var subscription: FrameSubscription? = null
    private val threads = ArrayList<Thread>()
    private val firstVideo = CountDownLatch(1)

    @Volatile private var paused = false

    /** A pause that waits for the TV card's key frame to reach the receiver ([setPaused] with afterKeyUs). Guarded by [lock]. */
    private class Pausing(val afterKeyUs: Long, val deadlineUs: Long, val done: CompletableDeferred<Boolean>) {
        /** The card's key frame, once sent; -1 before. */
        var cardFrameId = -1L
    }

    private var pausing: Pausing? = null
    /** The last key frame sent: its capture time (µs) and frame id, so a pause can find a card already sent. */
    private var lastKeyPtsUs = Long.MIN_VALUE
    private var lastKeyFrameId = -1L
    /** The sound's share of « Synchro du son » (µs, never negative), changed live by [setAudioDelayUs]. */
    @Volatile private var audioDelayUs = 0L
    private var waitingForKey = true
    private var videoFrames = 0L
    private var baseUs = Long.MIN_VALUE
    private var lastVideoRtp = -1L
    private var lastAudioRtp = -1L
    private var startedUs = 0L
    private var lostReported = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startedUs = nowUs()
        val tracks = if (audio != null) setOf(Track.Video, Track.Audio) else setOf(Track.Video)
        val sub = bus.subscribe("googlecast", tracks, maxLatencyMs = 500)
        subscription = sub
        threads += Thread({ pump(sub) }, "cast-stream-pump")
        threads += Thread({ rtcpLoop() }, "cast-stream-rtcp")
        threads += Thread({ clockLoop() }, "cast-stream-clock")
        threads.forEach { it.isDaemon = true; it.start() }
    }

    /** Waits until the first video frame left (true), or [timeoutMs] passed. */
    fun awaitFirstFrame(timeoutMs: Long): Boolean = firstVideo.await(timeoutMs, TimeUnit.MILLISECONDS)

    /**
     * Stamps the sound [us] after its capture from the next frame on: the receiver plays it that much later. Moving
     * it later leaves a short gap; sooner, the frames whose times would go back are dropped (a short skip).
     */
    fun setAudioDelayUs(us: Long) { audioDelayUs = maxOf(0L, us) }

    /**
     * Pauses ([p]) or resumes sending. With [afterKeyUs] (the TV card's key frame time), the pause waits until that key
     * frame (or a later one) was sent and the receiver acknowledged it, [PAUSE_DEADLINE_US] at most: the TV keeps the
     * card rather than the last frame of the screen. The result completes once the pause took effect: true when the
     * receiver had the card, false when the deadline passed (or no card was waited for, or the pause was cancelled
     * by a resume). Resuming while such a pause waits cancels it.
     */
    fun setPaused(p: Boolean, afterKeyUs: Long? = null): Deferred<Boolean> {
        var cancelled: CompletableDeferred<Boolean>? = null
        val result: Deferred<Boolean>
        synchronized(lock) {
            val waiting = pausing
            if (p) {
                if (paused) return CompletableDeferred(false)
                if (waiting != null) return waiting.done
                if (afterKeyUs != null) {
                    val d = CompletableDeferred<Boolean>()
                    pausing = Pausing(afterKeyUs, nowUs() + PAUSE_DEADLINE_US, d).also {
                        // The card's key frame may have left before the pause was asked.
                        if (lastKeyFrameId >= 0 && lastKeyPtsUs >= afterKeyUs) it.cardFrameId = lastKeyFrameId
                    }
                    result = d
                } else {
                    paused = true
                    return CompletableDeferred(false)
                }
            } else {
                if (waiting != null) {
                    pausing = null
                    cancelled = waiting.done
                } else if (!paused) {
                    return CompletableDeferred(false)
                }
                paused = false
                waitingForKey = true
                result = CompletableDeferred(false)
            }
        }
        cancelled?.complete(false)
        if (!p) requestKeyFrame()
        wakeClock()
        return result
    }

    /** Ends a pause that waits for the card once the receiver has it, or its deadline passed. Under [lock]. */
    private fun settlePausing(now: Long): CompletableDeferred<Boolean>? {
        val w = pausing ?: return null
        val acked = w.cardFrameId >= 0 && video.isAcked(w.cardFrameId)
        if (!acked && now < w.deadlineUs) return null
        pausing = null
        paused = true
        cardAcked = acked
        return w.done
    }

    /** Whether nothing is sent now (a pause that waits for the card is not one yet). */
    val isPaused: Boolean get() = paused

    /** Whether the last pause after a card saw the receiver acknowledge it. */
    @Volatile var cardAcked = false
        private set

    private fun pump(sub: FrameSubscription) {
        while (running.get()) {
            val f = sub.poll(250) ?: if (sub.isClosed) return else continue
            runCatching { onFrame(f) }
        }
    }

    /** One frame from the bus (also called directly by tests). */
    internal fun onFrame(f: EncodedFrame) {
        val now = nowUs()
        var askKey = false
        var kickAt: Long? = null
        var wake = false
        synchronized(lock) {
            if (paused) return
            // Pausing after the card: its pictures go on, the sound is already the pause's.
            if (pausing != null && f.track == Track.Audio) return
            if (baseUs == Long.MIN_VALUE) baseUs = f.ptsUs
            when (f.track) {
                Track.Video -> {
                    if (waitingForKey && !f.key) return
                    val ref = f.ptsUs + videoDelayUs
                    var rtp = (ref - baseUs) * CastStreaming.VIDEO_TIMEBASE / 1_000_000L
                    if (rtp <= lastVideoRtp) rtp = lastVideoRtp + 1
                    if (video.enqueue(f.data, rtp, ref, f.key, now)) {
                        lastVideoRtp = rtp
                        if (f.key) { lastKeyPtsUs = f.ptsUs; lastKeyFrameId = video.lastFrameId }
                        pausing?.let { w -> if (w.cardFrameId < 0 && f.key && f.ptsUs >= w.afterKeyUs) w.cardFrameId = video.lastFrameId }
                        waitingForKey = false
                        videoFrames++
                        firstVideo.countDown()
                        kickAt = video.nextKickstartUs()
                    } else {
                        // Dropped (the receiver is far behind): the frames after it cannot be decoded until the
                        // next key frame.
                        waitingForKey = true
                        askKey = true
                    }
                }
                Track.Audio -> {
                    val a = audio ?: return
                    val cfg = aacConfig ?: return
                    val ref = f.ptsUs + audioDelayUs
                    var rtp = (ref - baseUs) * a.timebase / 1_000_000L
                    if (rtp <= lastAudioRtp) {
                        // The sound was moved sooner: what would play before the last frame sent is skipped.
                        if (lastAudioRtp - rtp > a.timebase / AUDIO_SKIP_DIVISOR) return
                        rtp = lastAudioRtp + 1
                    }
                    if (a.enqueue(Aac.withAdts(cfg, f.data), rtp, ref, true, now)) {
                        lastAudioRtp = rtp
                        kickAt = a.nextKickstartUs()
                    }
                }
            }
            // This frame's kickstart comes before the clock's planned wake-up: it plans again.
            wake = kickAt != null && kickAt < clockPlannedUs
        }
        if (wake) wakeClock()
        if (askKey) requestKeyFrame()
    }

    private fun rtcpLoop() {
        val buf = ByteArray(2048)
        runCatching { socket.soTimeout = 250 }
        while (running.get()) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (running.get()) reportLost("UDP socket: ${e.message}")
                return
            }
            onRtcp(buf.copyOf(packet.length))
        }
    }

    /** One RTCP packet from the receiver (also called directly by tests). */
    internal fun onRtcp(packet: ByteArray) {
        val now = nowUs()
        var pictureLost = false
        val settled = synchronized(lock) {
            if (video.onRtcp(packet, now).pictureLost) pictureLost = true
            audio?.onRtcp(packet, now)
            settlePausing(now)
        }
        settled?.complete(cardAcked)
        if (pictureLost) requestKeyFrame()
    }

    /**
     * Sender Reports, kickstarts, figures and the link check, each when due: the thread sleeps until the earliest of
     * them (a new frame or a resume wakes it sooner), rather than waking every few milliseconds. Paused, only the
     * reports, the figures and the link check remain: it sleeps up to [SR_INTERVAL_US] at a time.
     */
    private fun clockLoop() {
        var nextReport = nowUs()
        var nextStats = nowUs()
        while (running.get()) {
            val now = nowUs()
            if (now >= nextReport) {
                sendReports(now)
                nextReport = now + SR_INTERVAL_US
            }
            val settled = synchronized(lock) {
                if (!paused) {
                    video.kickstart(now)
                    audio?.kickstart(now)
                }
                settlePausing(now)
            }
            settled?.complete(cardAcked)
            if (now >= nextStats) {
                publishStats()
                synchronized(lock) { video.fractionLost }?.let { l -> onBitrateHint?.invoke(l) }
                nextStats = now + 1_000_000
            }
            // Planned under the session's lock: a frame enqueued after it compares its kickstart with the plan.
            val wakeAt = synchronized(lock) {
                val lastRtcp = maxOf(video.lastRtcpUs, audio?.lastRtcpUs ?: 0L, startedUs)
                if (now - lastRtcp > rtcpTimeoutUs) {
                    null.also { lostFor = now - lastRtcp }
                } else {
                    val kick = if (paused) Long.MAX_VALUE
                    else minOf(video.nextKickstartUs() ?: Long.MAX_VALUE, audio?.nextKickstartUs() ?: Long.MAX_VALUE)
                    minOf(nextReport, nextStats, kick, lastRtcp + rtcpTimeoutUs + 1, pausing?.deadlineUs ?: Long.MAX_VALUE)
                        .coerceIn(now + MIN_CLOCK_SLEEP_US, now + SR_INTERVAL_US)
                        .also { clockPlannedUs = it }
                }
            }
            if (wakeAt == null) {
                reportLost("no RTCP from the receiver for ${lostFor / 1000} ms")
                return
            }
            try {
                clockLock.withLock {
                    var left = (wakeAt - nowUs()) * 1000
                    while (!clockWoken && left > 0 && running.get()) left = clockSignal.awaitNanos(left)
                    clockWoken = false
                }
            } catch (_: InterruptedException) {
                return
            }
            synchronized(lock) { clockPlannedUs = Long.MIN_VALUE }
        }
    }

    /** Wakes the clock thread before its planned time (a frame whose kickstart comes sooner, a resume). */
    private fun wakeClock() {
        clockLock.withLock {
            clockWoken = true
            clockSignal.signalAll()
        }
    }

    private val clockLock = ReentrantLock()
    private val clockSignal = clockLock.newCondition()
    private var clockWoken = false
    /** When the clock thread plans to wake ([nowUs]'s clock); Long.MIN_VALUE while it works. Guarded by [lock]. */
    private var clockPlannedUs = Long.MIN_VALUE
    private var lostFor = 0L

    /** Sends a Sender Report for each stream that has sent a frame (also called directly by tests). */
    internal fun sendReports(now: Long) {
        val reports = synchronized(lock) { listOfNotNull(video.senderReport(now), audio?.senderReport(now)) }
        for (r in reports) send(r)
    }

    private fun publishStats() {
        _stats.value = synchronized(lock) {
            Stats(
                playoutDelayMs = video.receiverPlayoutDelayMs,
                roundTripMs = video.roundTripUs.takeIf { it > 0 }?.let { (it / 1000).toInt() },
                videoFramesSent = videoFrames,
                retransmissions = video.retransmitted + (audio?.retransmitted ?: 0),
            )
        }
    }

    private val send = udpSender(socket)

    private fun reportLost(reason: String) {
        synchronized(lock) {
            if (lostReported) return
            lostReported = true
        }
        onLost(reason)
    }

    fun close() {
        synchronized(lock) { pausing?.also { pausing = null } }?.done?.complete(false)
        if (!running.compareAndSet(true, false)) {
            runCatching { socket.close() }
            return
        }
        subscription?.close()
        runCatching { socket.close() }
        wakeClock()
        threads.forEach { it.interrupt() }
        firstVideo.countDown()
    }

    companion object {
        /** Open Screen `kRtcpReportInterval`. */
        const val SR_INTERVAL_US = 500_000L
        /** How long a pause waits for the receiver to acknowledge the TV card's key frame. */
        const val PAUSE_DEADLINE_US = 1_500_000L
        /** The clock thread's shortest sleep (a kickstart already due is sent on the next turn). */
        const val MIN_CLOCK_SLEEP_US = 2_000L
        /** A sound frame stamped more than 1/50 s before the last one sent (the sound moved sooner) is skipped. */
        const val AUDIO_SKIP_DIVISOR = 50

        /**
         * A UDP socket on the phone's Wi-Fi address (when known), through [network] when given (the Wi-Fi that reaches
         * the receiver, even when the default network is mobile data), connected to the receiver.
         */
        fun openSocket(localAddress: String?, host: String, port: Int, network: CastNetwork? = null): DatagramSocket {
            val s = DatagramSocket(null as java.net.SocketAddress?)
            try {
                network?.bind(s)
                s.bind(if (localAddress != null) InetSocketAddress(localAddress, 0) else InetSocketAddress(0))
                runCatching { s.sendBufferSize = 1 shl 20 }
                runCatching { s.trafficClass = 0x88 } // DSCP AF41, as Open Screen marks Cast Streaming.
                s.connect(InetSocketAddress(host, port))
            } catch (e: Exception) {
                s.close()
                throw e
            }
            return s
        }

        /** Puts a packet on [socket]; a failure loses it (the receiver NACKs it). */
        fun udpSender(socket: DatagramSocket): (ByteArray) -> Unit = { packet ->
            try {
                socket.send(DatagramPacket(packet, packet.size))
            } catch (_: Exception) {
            }
        }

        /** Whether the bus's audio can be sent: AAC-LC whose config matches what was offered. */
        fun audioUsable(codec: AudioCodec?, config: ByteArray?): Boolean = codec == AudioCodec.Aac && config != null && config.size >= 2
    }
}
