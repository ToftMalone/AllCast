package com.allcast.capture

/**
 * Keeps the phone quiet while, and only while, its sound really goes to the TV, for one capture.
 *
 * Android's playback capture loops the sound back to Allcast AND keeps playing it on the phone
 * (AudioPlaybackCaptureConfiguration's mix is LOOP_BACK|RENDER; an app cannot change that), so the phone's media
 * volume is what silences the phone. On AOSP the captured leg stays at full level whatever that volume is (its
 * remote-submix output has a fixed volume), but a build may forward the stream's mute to it: then muting would silence
 * the TV too.
 *
 * So:
 * - nothing happens until the sound is [wanted] (« Son sur la TV » on, RECORD_AUDIO granted, the capture open, a
 *   protocol carrying sound, not paused) AND the capture hears real sound ([onFrame]: a peak of at least
 *   [SIGNAL_PEAK]): an app that forbids capture keeps its sound on the phone, where it can still be heard;
 * - then the phone is muted, and the capture listened to for [CHECK_MS]: real sound again proves the mute leaves it
 *   alone. Only silence means the mute silenced the capture too: the phone goes to its lowest step instead
 *   ([PhoneQuiet.Lowest], nearly inaudible) and the capture is checked again; silence once more gives up (the phone
 *   keeps its volume: a silent TV is worse than a phone that plays too);
 * - the volume is given back as soon as the sound is no longer wanted, and when the capture ends ([close]).
 *
 * The user stays in charge: a volume turned up during the cast is not lowered again ([tick] notes it once).
 * Every step is one line for the technical journal ([note]). [now] is in milliseconds.
 */
class PhoneMute(
    private val keeper: VolumeKeeper,
    private val note: (String) -> Unit,
    private val now: () -> Long,
) {
    enum class State { Off, Waiting, Checking, Quiet, GaveUp }

    var state = State.Off
        private set
    private var mode = PhoneQuiet.Muted
    private var checkUntil = 0L
    private var wanted = false
    private var userNoted = false
    private var closed = false

    /** Whether the phone's sound should go quiet now; [why] says why not (for the journal). */
    @Synchronized
    fun update(wanted: Boolean, why: String) {
        if (closed || wanted == this.wanted) return
        this.wanted = wanted
        if (wanted) {
            if (state == State.Off) state = State.Waiting
            return
        }
        val held = state == State.Checking || state == State.Quiet
        if (state != State.GaveUp) state = State.Off
        if (held) keeper.release(this)?.let { note("$it: $why") }
    }

    /** One block of captured sound, its peak (0 to 32767), before anything replaces it with silence. */
    @Synchronized
    fun onFrame(peak: Int) {
        if (closed) return
        val signal = peak >= SIGNAL_PEAK
        when (state) {
            State.Waiting -> if (signal) quiet(PhoneQuiet.Muted)
            State.Checking -> when {
                signal -> {
                    state = State.Quiet
                    note(
                        if (mode == PhoneQuiet.Muted) "phone muted, and the capture still hears the sound: it goes to the TV only"
                        else "phone at its lowest step, and the capture still hears the sound",
                    )
                }
                now() >= checkUntil -> if (mode == PhoneQuiet.Muted) {
                    note("the capture went silent when the phone was muted (this Android build mutes it too): lowest step instead")
                    quiet(PhoneQuiet.Lowest)
                } else {
                    state = State.GaveUp
                    val back = keeper.release(this)
                    note("the capture went silent at the phone's lowest step too: the phone keeps its volume (${back ?: "nothing to give back"})")
                }
            }
            else -> Unit
        }
    }

    private fun quiet(mode: PhoneQuiet) {
        this.mode = mode
        val r = keeper.hold(this, mode)
        note(r.detail)
        if (!r.quiet) {
            // A fixed volume, or Android refused: nothing more to try.
            state = State.GaveUp
            keeper.release(this)
            return
        }
        state = State.Checking
        checkUntil = now() + CHECK_MS
    }

    /** About once a second: notes once a volume the user turned up meanwhile (it is not lowered again). */
    @Synchronized
    fun tick() {
        if (closed || userNoted || state != State.Quiet) return
        if (!keeper.quiet()) {
            userNoted = true
            note("phone volume turned up during the cast: the phone plays the sound too (Allcast does not lower it again)")
        }
    }

    /** The capture ends: the volume is given back. */
    @Synchronized
    fun close(why: String = "cast ended") {
        if (closed) return
        closed = true
        val held = state == State.Checking || state == State.Quiet
        state = State.Off
        if (held) keeper.release(this)?.let { note("$it: $why") }
    }

    companion object {
        /** A peak below this (about −78 dBFS) is silence: what an app that forbids capture gives, or nothing playing. */
        const val SIGNAL_PEAK = 4
        /** How long the capture is listened to after the phone goes quiet. */
        const val CHECK_MS = 2_000L
    }
}

/**
 * What the capture hears, for the technical journal without flooding it: the first real sound, then each stretch of
 * silence that lasts [SILENCE_MS] (at most [MAX_SILENCE_LINES] of them) and the sound coming back after it.
 */
class SoundLevelLog(private val note: (String) -> Unit, private val now: () -> Long) {
    private var startedAt = -1L
    private var heard = false
    private var silentSince = -1L
    private var silenceNoted = false
    private var silenceLines = 0
    var peak = 0
        private set
    var frames = 0L
        private set
    var signalFrames = 0L
        private set

    @Synchronized
    fun onFrame(framePeak: Int) {
        val t = now()
        if (startedAt < 0) startedAt = t
        frames++
        if (framePeak > peak) peak = framePeak
        if (framePeak >= PhoneMute.SIGNAL_PEAK) {
            signalFrames++
            if (!heard) {
                heard = true
                note("sound capture: real sound after ${seconds(t - startedAt)} s (peak ${dbfs(framePeak)})")
            } else if (silenceNoted) {
                note("sound capture: sound again after ${seconds(t - silentSince)} s of silence")
            }
            silentSince = -1
            silenceNoted = false
        } else {
            if (silentSince < 0) silentSince = t
            if (!silenceNoted && t - silentSince >= SILENCE_MS && silenceLines < MAX_SILENCE_LINES) {
                silenceNoted = true
                silenceLines++
                note(
                    if (!heard) "sound capture: only silence for ${SILENCE_MS / 1000} s (nothing plays, or the app playing forbids capture)"
                    else "sound capture: silence for ${SILENCE_MS / 1000} s",
                )
            }
        }
    }

    private fun seconds(ms: Long) = String.format(java.util.Locale.ROOT, "%.1f", ms / 1000.0)

    companion object {
        const val SILENCE_MS = 10_000L
        const val MAX_SILENCE_LINES = 3

        /** A 16-bit peak in dBFS, for the journal. */
        fun dbfs(peak: Int): String =
            if (peak <= 0) "silence" else String.format(java.util.Locale.ROOT, "%.0f dBFS", 20 * kotlin.math.log10(peak / 32767.0))

        /** The largest absolute sample of [len] bytes of 16-bit little-endian PCM. */
        fun peak(pcm: ByteArray, len: Int = pcm.size): Int {
            var max = 0
            var i = 0
            while (i + 1 < len) {
                val v = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
                val a = if (v < 0) -v else v
                if (a > max) max = a
                i += 2
            }
            return minOf(max, 32767)
        }
    }
}
