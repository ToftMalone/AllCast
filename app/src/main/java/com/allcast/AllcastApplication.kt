package com.allcast

import android.app.Application
import com.allcast.data.SettingsRepository

open class AllcastApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        com.allcast.util.Res.context = this
        startLocale = resources.configuration.locales[0]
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
}
