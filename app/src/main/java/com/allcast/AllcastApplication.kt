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
        // A newer release is searched for every five hours, also while the app is closed.
        runCatching { com.allcast.update.UpdateWatch.schedule(this) }
    }

    /**
     * A crash gives the phone's volume back before the process dies (synchronously), writes its cause for the journal
     * of the next launch (CrashLog: this phone only, nothing sent), then hands it to the handler there was before,
     * which shows the crash and ends the process, rather than leaving the phone muted until the next start. Coroutine
     * crashes no handler takes end here too. Installed once per process.
     */
    private fun giveVolumeBackOnCrash() {
        if (!crashHandler.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(
            crashLog.handler(previous) { com.allcast.capture.PhoneSilencer.restoreNow() },
        )
    }

    /**
     * The cause of the last crash, in the private no-backup folder until the user clears it in the journal (or a newer
     * crash replaces it). Read only when the journal asks for it.
     */
    open val crashLog by lazy {
        com.allcast.cast.CrashLog(java.io.File(noBackupFilesDir, "last_crash.txt"), BuildConfig.VERSION_NAME)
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

    /** The phone's own Wi-Fi link (band, signal, speed), read for the session's technical info. */
    open val wifiLink: com.allcast.data.WifiLinkSource by lazy { com.allcast.data.AndroidWifiLinkSource(this) }

    /** The phone's photos and videos, for « Photos et vidéos » (read only while that page shows, nothing kept). */
    open val gallery: com.allcast.data.MediaSource by lazy { com.allcast.data.MediaRepository(this) }

    /** The thumbnails of what another app shared. */
    open val shareThumbnails: com.allcast.data.Thumbnails by lazy { com.allcast.share.ShareThumbnails(this) }

    /** What another app shared to Allcast (« Partager »), in memory only. With the process, as the cast that shows it. */
    open val share: com.allcast.share.ShareDesk by lazy { shareDesk(com.allcast.share.AndroidShareReader(this)) }

    protected fun shareDesk(reader: com.allcast.share.ShareReader) = com.allcast.share.ShareDesk(
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        reader,
        object : com.allcast.share.ShareHolder {
            override fun hold(uris: List<String>) =
                com.allcast.share.ShareHoldService.start(this@AllcastApplication, uris.map(android.net.Uri::parse))
            override fun release() {
                com.allcast.share.ShareHoldService.stop(this@AllcastApplication)
                (shareThumbnails as? com.allcast.share.ShareThumbnails)?.clear()
            }
        },
        kotlinx.coroutines.flow.combine(cast.session, cast.connect, cast.pin) { s, c, p ->
            com.allcast.share.CastNow(busy = s != null || c != null || p != null, media = s?.takeIf { it.isMedia }?.startedAt, screen = s?.isMedia == false)
        }.distinctUntilChanged(),
        show = { cast.showMedia(it) },
        note = { cast.journal.record("Phone", null, com.allcast.cast.CastJournal.Step.Begin, com.allcast.cast.CastJournal.Outcome.Ok, detail = it) },
        abandoned = { cast.cancelAsked(mediaOnly = true) },
    )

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
            // What a Cast receiver says of itself when Allcast connects goes to discovery (its standby state).
            com.allcast.cast.Protocols.registry(onCastStatus = { id, status -> discovery.onCastStatus(id, status) }),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        )
    }
}
