package com.allcast.capture

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import com.allcast.model.ScreenSource

/**
 * The system's screen capture consent (one per session on Android 14+): « Écran entier » asks for the whole default
 * display; « Une seule appli » (Android 14+) lets the user pick the app in the system's dialog. Before 14 only the
 * whole screen exists.
 */
object ProjectionConsent {
    fun intent(context: Context, source: ScreenSource): Intent {
        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        if (Build.VERSION.SDK_INT >= 34) {
            val config = runCatching {
                if (source == ScreenSource.WholeScreen) MediaProjectionConfig.createConfigForDefaultDisplay()
                else MediaProjectionConfig.createConfigForUserChoice()
            }.getOrNull()
            if (config != null) return mpm.createScreenCaptureIntent(config)
        }
        return mpm.createScreenCaptureIntent()
    }
}
