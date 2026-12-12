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
 * - then the phone is muted, and the capture listened to until [CHECK_MS]. What it hears in the first [SETTLE_MS] does
 *   not count: the capture's buffers still hold sound from before the mute. Real sound after that proves the mute
 *   leaves the capture alone. Only silence means the mute silenced the capture too (or the sound stopped): the phone
 *   goes to its lowest step instead ([PhoneQuiet.Lowest], nearly inaudible) and the capture is checked again; silence
 *   once more gives the volume back, and the next real sound starts again from the mute; after [MAX_FAILURES] such
 *   rounds the phone keeps its volume for the rest of the capture (a silent TV is worse than a phone that plays too);
 * - a phone kept quiet while the capture hears only silence for [QUIET_SILENCE_MS] gets its volume back until the
 *   capture hears sound again: an app that forbids capture (or a capture that stopped) is then heard on the phone
 *   rather than nowhere;
 * - the volume is given back as soon as the sound is no longer wanted, and when the capture ends ([close]).
 *
 * The user stays in charge: a volume turned up during the cast is not lowered again, for the rest of the capture
 * ([tick] notes it once). Every step is one line for the technical journal ([note]), at most [MAX_LINES] of them
 * besides the last one. [now] is in milliseconds.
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
    /** The way tried first: the mute, or the lowest step once the mute was seen to silence the capture. */
    private var preferred = PhoneQuiet.Muted
    private var quietAt = 0L
    private var silentSince = -1L
    private var failures = 0
    private var wanted = false
    private var userNoted = false
    private var closed = false
    private var lines = 0

    private fun say(line: String) {
        lines++
        when {
            lines <= MAX_LINES -> note(line)
            lines == MAX_LINES + 1 -> note("phone mute: further changes are not noted (only the last one)")
        }
    }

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
        if (held) keeper.release(this)?.let { say("$it: $why") }
    }

    /** One block of captured sound, its peak (0 to 32767), before anything replaces it with silence. */
    @Synchronized
    fun onFrame(peak: Int) {
        if (closed) return
        val signal = peak >= SIGNAL_PEAK
        val t = now()
        when (state) {
            State.Waiting -> if (signal) quiet(preferred)
            State.Checking -> when {
                // Still the sound from before the phone went quiet.
                t < quietAt + SETTLE_MS -> Unit
                signal -> {
                    state = State.Quiet
                    silentSince = -1
                    say(
                        if (mode == PhoneQuiet.Muted) "phone muted, and the capture still hears the sound: it goes to the TV only"
                        else "phone at its lowest step, and the capture still hears the sound",
                    )
                }
                t >= quietAt + CHECK_MS -> if (mode == PhoneQuiet.Muted) {
                    say("the capture went silent when the phone was muted (this Android build may mute it too, or the sound stopped): lowest step instead")
                    preferred = PhoneQuiet.Lowest
                    quiet(PhoneQuiet.Lowest)
                } else {
                    failures++
                    // Back to the mute next time: this silence may only have been the sound stopping.
                    preferred = PhoneQuiet.Muted
                    val back = keeper.release(this) ?: "nothing to give back"
                    if (failures >= MAX_FAILURES) {
                        state = State.GaveUp
                        say("the capture went silent at the phone's lowest step too, $failures times: the phone keeps its volume for this cast ($back)")
                    } else {
                        state = State.Waiting
                        say("the capture went silent at the phone's lowest step too: $back; tried again when the capture hears sound")
                    }
                }
            }
            State.Quiet -> if (signal) silentSince = -1 else {
                if (silentSince < 0) silentSince = t
                else if (t - silentSince >= QUIET_SILENCE_MS) {
                    state = State.Waiting
                    val back = keeper.release(this) ?: "nothing to give back"
                    say("only silence captured for ${QUIET_SILENCE_MS / 1000} s with the phone quiet (nothing plays, or the app playing forbids capture): $back, until the capture hears sound again")
                }
            }
            else -> Unit
        }
    }

    private fun quiet(mode: PhoneQuiet) {
        this.mode = mode
        val r = keeper.hold(this, mode)
        say(r.detail)
        if (!r.quiet) {
            // A fixed volume, or Android refused: nothing more to try.
            state = State.GaveUp
            keeper.release(this)
            return
        }
        state = State.Checking
        quietAt = now()
    }

    /**
     * About once a second: a volume the user turned up meanwhile is noted once and left as it is for the rest of the
     * capture (Allcast does not make the phone quiet again).
     */
    @Synchronized
    fun tick() {
        if (closed || userNoted || (state != State.Quiet && state != State.Checking)) return
        if (!keeper.quiet()) {
            userNoted = true
            state = State.GaveUp
            val back = keeper.release(this)
            say("phone volume turned up during the cast: the phone plays the sound too (Allcast does not lower it again${back?.let { "; $it" } ?: ""})")
        }
    }

    /** The capture ends: the volume is given back. */
    @Synchronized
    fun close(why: String = "cast ended") {
        if (closed) return
        closed = true
        val held = state == State.Checking || state == State.Quiet
        state = State.Off
        // Always noted, whatever the limit: the journal must say the volume came back.
        if (held) keeper.release(this)?.let { note("$it: $why") }
    }

    companion object {
        /** A peak below this (about −78 dBFS) is silence: what an app that forbids capture gives, or nothing playing. */
        const val SIGNAL_PEAK = 4
        /** After the phone goes quiet, how long what the capture hears is still sound from before (its buffers). */
        const val SETTLE_MS = 500L
        /** How long the capture is listened to after the phone goes quiet. */
        const val CHECK_MS = 2_000L
        /** Silence captured this long while the phone is quiet gives the volume back until sound comes again. */
        const val QUIET_SILENCE_MS = 5_000L
        /** Rounds where the capture went silent however the phone was quiet, before giving up for the capture. */
        const val MAX_FAILURES = 2
        /** Journal lines at most (the volume given back at the end is always noted). */
        const val MAX_LINES = 40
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
