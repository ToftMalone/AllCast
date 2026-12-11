package com.allcast.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlackFrameDetectorTest {
    private fun frame(blackShare: Double, n: Int = 1000): ByteArray {
        val b = ByteArray(n * 4)
        val black = (n * blackShare).toInt()
        for (i in 0 until n) {
            val v = if (i < black) 1 else 180
            b[i * 4] = v.toByte(); b[i * 4 + 1] = v.toByte(); b[i * 4 + 2] = v.toByte(); b[i * 4 + 3] = -1
        }
        return b
    }

    @Test fun blackForTwoSecondsIsProtected() {
        val d = BlackFrameDetector()
        assertFalse(d.offer(frame(1.0), 0))
        assertFalse(d.offer(frame(1.0), 1_000))
        assertTrue(d.offer(frame(1.0), 2_000))
        // Nearly black (a status bar's few pixels): still protected.
        assertTrue(d.offer(frame(0.98), 2_250))
        // A picture: at once.
        assertFalse(d.offer(frame(0.5), 2_500))
        assertFalse(d.offer(frame(1.0), 3_000))
    }

    @Test fun aDarkPictureIsNot() {
        val d = BlackFrameDetector()
        for (t in 0L..5_000L step 250) assertFalse(d.offer(frame(0.9), t))
    }
}
