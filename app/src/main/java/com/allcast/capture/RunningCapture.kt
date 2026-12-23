package com.allcast.capture

import com.allcast.cast.CaptureHandle
import java.io.Closeable

/**
 * A capture as [MirrorService] runs it: the phone's screen ([ScreenCapture]), or the photos and videos chosen in Allcast
 * (com.allcast.capture.media.MediaCapture).
 */
internal interface RunningCapture : CaptureHandle, Closeable {
    /**
     * Called when the capture hears sound after a second or more without: another app may have started playing, and
     * taken the volume keys' priority ([TvVolumeKeys.reassert]). Never called by a capture that hears no other app.
     */
    var onSoundStart: (() -> Unit)?

    /** A volume key went to the TV ([TvVolumeKeys]). */
    fun onTvVolumeKey()
}
