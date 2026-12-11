package com.allcast

import android.app.Application
import com.allcast.data.SettingsRepository

open class AllcastApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        com.allcast.util.Res.context = this
        startLocale = resources.configuration.locales[0]
        // A session that never ended (the process died) may have left the phone muted.
        runCatching { com.allcast.capture.PhoneSilencer.restoreAfterCrash(this) }
    }

    /** Language the process started in: labels built once are in this language. */
    var startLocale: java.util.Locale? = null
        private set

    open val settings by lazy { SettingsRepository(this) }
    /** The phone's photos, videos and music. */
    val media by lazy { com.allcast.data.MediaRepository(this) }
    open val updater by lazy { com.allcast.update.AppUpdater(this, BuildConfig.VERSION_NAME) }
    /** The screens around: searched while the app is in the foreground (MainActivity), forgotten when it leaves. */
    open val discovery: com.allcast.discovery.Discovery by lazy { com.allcast.discovery.DeviceDiscovery(this) }
    /**
     * The casting core (docs/cast-core.md): connections, the mirroring session, the remote player. Lives with the
     * process, so that a cast goes on when the activity is gone (notification, tile).
     */
    open val cast: com.allcast.cast.CastController by lazy {
        com.allcast.cast.CastController(
            com.allcast.cast.AndroidCastHost(this, settings, media),
            com.allcast.cast.Protocols.registry(),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        )
    }
}
