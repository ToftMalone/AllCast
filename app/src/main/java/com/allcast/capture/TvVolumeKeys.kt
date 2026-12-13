package com.allcast.capture

import android.content.Context
import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.allcast.cast.RemoteVolume
import com.allcast.cast.TvVolume

/**
 * The phone's volume keys on the TV while a cast carries the phone's sound to it, as Google Cast does: a media session
 * whose playback is remote ([MediaSession.setPlaybackToRemote]) with a [VolumeProvider] of [RemoteVolume.STEPS] steps.
 * Android then sends the keys (and the volume panel's slider, which shows the TV's volume) to it instead of changing
 * the phone's media volume; [onStep] and [onSet] pass them on to the TV. The phone's own volume (muted by
 * [PhoneMute]) is left as it is.
 *
 * Android gives the keys to the session that started playing last: when another app starts playing (its session goes
 * first), [reassert] puts this one back in front. The session shows no notification and takes no media buttons.
 * Main thread only.
 */
class TvVolumeKeys(
    private val context: Context,
    /** One key press: −1 or 1. */
    private val onStep: (Int) -> Unit,
    /** The panel's slider dragged to a step. */
    private val onSet: (Int) -> Unit,
) {
    private var session: MediaSession? = null
    private var provider: VolumeProvider? = null

    /** Whether the keys go to the TV now. */
    val active: Boolean get() = session != null

    /** The TV's volume now ([volume] null: the keys go back to the phone). */
    fun update(volume: TvVolume?) {
        if (volume == null) { release(); return }
        val p = provider
        if (p == null) create(volume.steps)
        else if (p.currentVolume != volume.steps) p.currentVolume = volume.steps
    }

    private fun create(steps: Int) {
        val p = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, RemoteVolume.STEPS, steps) {
            override fun onAdjustVolume(direction: Int) {
                when (direction) {
                    AudioManager.ADJUST_RAISE, AudioManager.ADJUST_LOWER -> {
                        // Shown at once; the TV's answer corrects it.
                        currentVolume = RemoteVolume.step(currentVolume, direction)
                        onStep(direction)
                    }
                    AudioManager.ADJUST_MUTE -> { currentVolume = 0; onSet(0) }
                    AudioManager.ADJUST_TOGGLE_MUTE -> if (currentVolume > 0) { currentVolume = 0; onSet(0) }
                    else -> Unit
                }
            }

            override fun onSetVolumeTo(volume: Int) {
                val v = volume.coerceIn(0, RemoteVolume.STEPS)
                currentVolume = v
                onSet(v)
            }
        }
        val s = runCatching { MediaSession(context, "allcast-tv-volume") }.onFailure { Log.w(TAG, "media session", it) }.getOrNull() ?: return
        runCatching {
            // Android hands the provider its key presses through the session's callback handler: a session without a
            // callback drops them (MediaSession.postToCallback), so the TV would never hear the keys. The callback
            // itself does nothing (no transport actions are declared, so media buttons are not taken).
            s.setCallback(object : MediaSession.Callback() {}, Handler(Looper.getMainLooper()))
            s.setPlaybackToRemote(p)
            s.setPlaybackState(playing())
            s.isActive = true
        }.onFailure {
            Log.w(TAG, "remote playback", it)
            runCatching { s.release() }
            return
        }
        session = s
        provider = p
    }

    /** Puts this session back in front of the others for the keys (another app started playing). */
    fun reassert() {
        val s = session ?: return
        runCatching {
            // Android moves a session to the front when it goes into a playing state from another one.
            s.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PAUSED, 0, 0f).build())
            s.setPlaybackState(playing())
        }
    }

    private fun playing() = PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1f).setActions(0).build()

    fun release() {
        session?.let { s -> runCatching { s.setCallback(null); s.isActive = false; s.release() } }
        session = null
        provider = null
    }

    private companion object {
        const val TAG = "AllcastTvVolume"
    }
}
