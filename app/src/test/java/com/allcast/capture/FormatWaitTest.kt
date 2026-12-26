package com.allcast.capture

import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatWaitTest {
    private fun video(gen: Int) = VideoFormat(1280, 720, 30, 4_000_000, byteArrayOf(1), byteArrayOf(2), gen)
    private val aac = AudioFormat(48_000, 2, AudioCodec.Aac)

    @Test fun captureEndingWhileWaitingAnswersAtOnce() = runTest {
        val v = MutableStateFlow<VideoFormat?>(null)
        val a = MutableStateFlow<AudioFormat?>(null)
        val ended = MutableStateFlow<CastError?>(null)
        val wait = async { awaitStreamFormat(v, a, ended, 1, wantAudio = true, timeoutMs = 60_000) }
        advanceTimeBy(1_000); runCurrent()
        assertFalse(wait.isCompleted)
        val stop = CastError.CaptureFailed("projection stopped")
        ended.value = stop
        runCurrent()
        assertTrue(wait.isCompleted)
        assertEquals(CastResult.Err(stop), wait.await())
    }

    @Test fun captureEndingWhileWaitingForSoundAnswersAtOnce() = runTest {
        val v = MutableStateFlow<VideoFormat?>(video(2))
        val a = MutableStateFlow<AudioFormat?>(null)
        val ended = MutableStateFlow<CastError?>(null)
        val wait = async { awaitStreamFormat(v, a, ended, 2, wantAudio = true, timeoutMs = 60_000) }
        runCurrent()
        assertFalse(wait.isCompleted)
        ended.value = CastError.CaptureFailed("closed")
        runCurrent()
        assertEquals(CastResult.Err(CastError.CaptureFailed("closed")), wait.await())
    }

    @Test fun waitsForTheCurrentGeneration() = runTest {
        val v = MutableStateFlow<VideoFormat?>(video(1))
        val a = MutableStateFlow<AudioFormat?>(null)
        val ended = MutableStateFlow<CastError?>(null)
        val wait = async { awaitStreamFormat(v, a, ended, 2, wantAudio = true, timeoutMs = 5_000) }
        runCurrent()
        assertFalse(wait.isCompleted)
        v.value = video(2)
        a.value = aac
        val r = wait.await() as CastResult.Ok
        assertEquals(2, r.value.video.generation)
        assertEquals(aac, r.value.audio)
    }

    /** A photo changed the encoder while the protocol waited: the newer one's format is the stream's. */
    @Test fun aNewerEncoderAnswersToo() = runTest {
        val v = MutableStateFlow<VideoFormat?>(video(1))
        val ended = MutableStateFlow<CastError?>(null)
        val wait = async { awaitStreamFormat(v, MutableStateFlow(aac), ended, 2, wantAudio = true, timeoutMs = 5_000) }
        runCurrent()
        v.value = video(3)
        assertEquals(3, (wait.await() as CastResult.Ok).value.video.generation)
    }

    @Test fun noFormatTimesOut() = runTest {
        val ended = MutableStateFlow<CastError?>(null)
        val r = awaitStreamFormat(MutableStateFlow(null), MutableStateFlow(null), ended, 1, false, 5_000)
        assertEquals(CastResult.Err(CastError.CaptureFailed("no video format")), r)
    }

    @Test fun noSoundKeepsTheVideo() = runTest {
        val ended = MutableStateFlow<CastError?>(null)
        val r = awaitStreamFormat(MutableStateFlow(video(3)), MutableStateFlow(null), ended, 3, true, 5_000)
        assertEquals(3, (r as CastResult.Ok).value.video.generation)
        assertEquals(null, r.value.audio)
    }
}
