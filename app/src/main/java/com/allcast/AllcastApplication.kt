package com.allcast

import android.app.Application
import com.allcast.data.SettingsRepository
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

open class AllcastApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        com.allcast.util.Res.context = this
        startLocale = resources.configuration.locales[0]
        // A session that never ended (the process died) may have left the phone muted.
        runCatching { com.allcast.capture.PhoneSilencer.restoreAfterCrash(this) }
        giveVolumeBackOnCrash()
    }

    /**
     * A crash gives the phone's volume back before the process dies (synchronously, then the handler there was before,
     * which shows the crash and ends the process), rather than leaving the phone muted until the next start.
     * Installed once per process.
     */
    private fun giveVolumeBackOnCrash() {
        if (!crashHandler.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { com.allcast.capture.PhoneSilencer.restoreNow() }
            // None before (a bare JVM, the tests): the error is still printed, as the JVM would have.
            if (previous != null) previous.uncaughtException(thread, error) else error.printStackTrace()
        }
    }

    /** Language the process started in: labels built once are in this language. */
    var startLocale: java.util.Locale? = null
        private set

    open val settings by lazy { SettingsRepository(this) }

    private companion object {
        val crashHandler = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    /** Its failures' technical detail goes to the technical log (the screen says it in a few words). */
    open val updater by lazy {
        com.allcast.update.AppUpdater(this, BuildConfig.VERSION_NAME) { detail ->
            cast.journal.record("GitHub", null, com.allcast.cast.CastJournal.Step.Update, com.allcast.cast.CastJournal.Outcome.Failed, detail = detail)
        }
    }
    /** The screens around: searched while the app is in the foreground (MainActivity), forgotten when it leaves. */
    open val discovery: com.allcast.discovery.Discovery by lazy {
        // The Wi-Fi Direct scans go to the casting core's technical journal (read when written: cast stays lazy).
        com.allcast.discovery.DeviceDiscovery(this, journal = { cast.journal })
    }
    /** Wake-on-LAN for a TV on standby (MainViewModel.wake): packets on the Wi-Fi only. */
    open val wakeSender: com.allcast.discovery.WakeSender by lazy { com.allcast.discovery.AndroidWakeSender(this) }

    /** The phone's own Wi-Fi link (band, signal, speed), read for the session's technical info. */
    open val wifiLink: com.allcast.data.WifiLinkSource by lazy { com.allcast.data.AndroidWifiLinkSource(this) }

    /**
     * The casting core (docs/cast-core.md): connections and the mirroring session. Lives with the
     * process, so that a cast goes on when the activity is gone (notification, tile).
     */
    open val cast: com.allcast.cast.CastController by lazy {
        com.allcast.cast.CastController(
            // Discovery's list, for a reconnection to find a TV back at another address (read once needed).
            com.allcast.cast.AndroidCastHost(this, settings) {
                discovery.snapshot.map { it.devices }.distinctUntilChanged()
            },
            com.allcast.cast.Protocols.registry(),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        )
    }
}
