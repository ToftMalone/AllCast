package com.allcast.protocol.airplay

import com.allcast.cast.LinkHealth
import com.allcast.capture.AutoQuality
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.capture.Track
import com.allcast.model.VideoCodec
import com.allcast.stream.H264
import com.allcast.stream.MuxFixtures
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live screen's link figures for adaptive « Auto » (MirrorStream.health): TCP gives no loss nor round trip, but a
 * receiver that stops reading holds the phone's writes and lets the pictures queue, which steps « Auto » down.
 */
class MirrorStreamHealthTest {
    @Test fun aReceiverThatStopsReadingShowsAsBackPressure() {
        val server = ServerSocket().apply {
            receiveBufferSize = 4096
            bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        }
        val client = Socket().apply {
            sendBufferSize = 4096
            connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), 2_000)
        }
        val peer = server.accept() // Never read.
        val bus = FrameBus()
        val healths = CopyOnWriteArrayList<LinkHealth>()
        val stream = MirrorStream(client, ByteArray(32) { it.toByte() }, bus, 0L, VideoCodec.H264, { healths += it }) {}.start()
        val running = AtomicBoolean(true)
        val pump = Thread {
            var n = 0
            while (running.get()) {
                val key = n % 60 == 0
                // A small first picture (it gets through), then pictures far bigger than the buffers.
                val slice = ByteArray(if (n == 0) 200 else 120_000) { (it + n).toByte() }.also { it[0] = if (key) 0x65 else 0x41 }
                val nals = if (key) listOf(MuxFixtures.SPS_HIGH_320, MuxFixtures.PPS_HIGH_320, slice) else listOf(slice)
                bus.publish(EncodedFrame(Track.Video, H264.annexB(nals), System.nanoTime() / 1000, key))
                n++
                Thread.sleep(33)
            }
        }.apply { isDaemon = true; start() }
        try {
            val end = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < end && healths.none { (it.writeBlockedMs ?: 0) > AutoQuality.BLOCKED_SEVERE_MS || it.busResets > 0 }) {
                Thread.sleep(50)
            }
            val h = healths.lastOrNull { (it.writeBlockedMs ?: 0) > AutoQuality.BLOCKED_SEVERE_MS || it.busResets > 0 }
            assertTrue("back-pressure seen: $healths", h != null)
            // No loss nor round trip on TCP.
            assertEquals(null, h!!.lossFraction)
            assertEquals(null, h.rttMs)
            // « Auto » at 1080p60 steps down at once (SEVERE).
            val auto = AutoQuality(listOf(Rung(720, 30), Rung(1080, 30), Rung(1080, 60)), 2, 0)
            val busy = AutoQuality.Sent(8_000_000, 8_709_120, 60, 60)
            assertEquals(null, auto.onSample(LinkHealth(), 1.0, 3_500, busy))
            val d = auto.onSample(h, 1.0, 4_000, busy)
            assertTrue("$d", d is AutoQuality.Decision.Move)
        } finally {
            running.set(false)
            stream.close()
            runCatching { peer.close() }
            runCatching { server.close() }
        }
    }
}
