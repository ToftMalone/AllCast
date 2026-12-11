package com.allcast.capture

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * « Le téléphone reste silencieux »: the phone's media volume is muted while its sound goes to the TV (playback
 * capture keeps its own leg at full level), and given back at the end. What it was is saved before muting, in
 * preferences, so that a crash cannot leave the phone muted: [restoreAfterCrash] runs at the next start.
 * The user stays in charge: if they turn the volume up during the session, it is not muted again.
 */
class PhoneSilencer(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Mutes the media stream; false when the device does not allow it (fixed volume). */
    fun mute(): Boolean {
        val am = audio ?: return false
        if (am.isVolumeFixed) return false
        if (!prefs.contains(KEY_VOLUME)) {
            prefs.edit()
                .putInt(KEY_VOLUME, am.getStreamVolume(AudioManager.STREAM_MUSIC))
                .putBoolean(KEY_MUTED, am.isStreamMute(AudioManager.STREAM_MUSIC))
                .apply()
        }
        runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0) }
            .onFailure { Log.w(TAG, "mute", it) }
        return isSilent()
    }

    /** Whether the phone's media sound is really off now. */
    fun isSilent(): Boolean {
        val am = audio ?: return false
        return am.isStreamMute(AudioManager.STREAM_MUSIC) || am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    }

    /** Gives back the volume saved by [mute] (nothing if it was not muted). */
    fun restore() {
        val am = audio ?: return
        if (!prefs.contains(KEY_VOLUME)) return
        val volume = prefs.getInt(KEY_VOLUME, -1)
        val wasMuted = prefs.getBoolean(KEY_MUTED, false)
        runCatching {
            if (!wasMuted) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            if (volume >= 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 && !wasMuted) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
            }
        }.onFailure { Log.w(TAG, "restore", it) }
        prefs.edit().clear().apply()
    }

    companion object {
        private const val TAG = "AllcastSilencer"
        private const val PREFS = "allcast_phone_volume"
        private const val KEY_VOLUME = "volume"
        private const val KEY_MUTED = "muted"

        /** At start: a volume saved by a session that never ended (the process died) is given back. */
        fun restoreAfterCrash(context: Context) = PhoneSilencer(context).restore()
    }
}
