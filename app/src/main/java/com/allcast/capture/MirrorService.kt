package com.allcast.capture

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.allcast.AllcastApplication
import com.allcast.capture.media.CodecVideoOpener
import com.allcast.capture.media.MediaCapture
import com.allcast.capture.media.PhotoLoader
import com.allcast.cast.CaptureHandle
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.ProjectionGrant
import com.allcast.data.Quality
import com.allcast.model.ScreenSource
import com.allcast.session.Awake
import com.allcast.session.CastNotifications
import com.allcast.session.MirrorNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The foreground service of a mirroring session (docs/research/android-platform.md §2.4):
 * - [prepare]: started as a `connectedDevice` service while Allcast is on screen, before the consent dialog (the
 *   single-app picker brings another app to the front, and a service may not start from the background);
 * - [start]: with the consent, promoted to `mediaProjection|connectedDevice`, then the projection and the
 *   [ScreenCapture] are created (in this order, as Android 14 requires);
 * - [startMedia]: the photos and videos chosen in Allcast ([MediaCapture]), with no projection: `connectedDevice` only,
 *   the screen left free to go off;
 * - keeps the screen on (the « Écran toujours allumé » setting), else the processor, and the Wi-Fi awake (low
 *   latency, and high performance before Android 14), until the TV is lost for good (while the cast waits for the
 *   phone's Wi-Fi, all of it stays);
 * - shows the ongoing notification, whose Pause, Arrêter and Se reconnecter drive the session through the controller;
 * - [stop]: a capture ends; the service, with the volume given back, once it runs no other capture.
 *
 * One capture at a time, of either kind (Android runs one projection per app): a new one closes the one before. A stop names the
 * capture it is for, so that an old session's late teardown never closes the capture of the session that replaced it.
 */
class MirrorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var capture: RunningCapture? = null
    /** The session's notification as last posted. */
    private var shown: Notification? = null
    /** What [wake] keeps awake now ([stayAwake]). */
    private var awake = Awake.Nothing
    // All held while the session sends; let go once the TV is lost and the attempts to reach it are over ([follow]).
    private var wake: PowerManager.WakeLock? = null
    private var lowLatency: WifiManager.WifiLock? = null
    private var highPerf: WifiManager.WifiLock? = null
    private var locksJob: Job? = null
    private var askJob: Job? = null
    private var notifJob: Job? = null
    private var volumeJob: Job? = null
    /** The phone's volume keys on the TV while the cast carries its sound ([TvVolumeKeys]). */
    private val keys by lazy {
        TvVolumeKeys(
            this,
            onStep = { d -> capture?.onTvVolumeKey(); app.cast.adjustTvVolume(d) },
            onSet = { v -> capture?.onTvVolumeKey(); app.cast.setTvVolumeSteps(v) },
        )
    }
    private var lastStartId = 0

    private val app get() = application as AllcastApplication

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_PREPARE -> foreground(projection = false)
            ACTION_START, ACTION_START_MEDIA, ACTION_START_TEST -> begin(intent.action != ACTION_START)
            CastNotifications.ACTION_PAUSE -> app.cast.togglePause()
            CastNotifications.ACTION_RECONNECT -> app.cast.reconnect()
            // The user's « Arrêter » (notification): ends the session, or the connection under way.
            CastNotifications.ACTION_STOP -> {
                app.cast.stopSession()
                if (capture == null) shutdown()
            }
            // The core's teardown of one capture (stop()).
            ACTION_SHUTDOWN -> stopRequested()
            null -> shutdown() // Restarted by the system after the process died: there is no session to go on with.
        }
        return START_NOT_STICKY
    }

    /** The stops asked since the last one ([stop]): each closes its own capture; the service goes once it runs none. */
    private fun stopRequested() {
        val asked = synchronized(stops) { stops.toList().also { stops.clear() } }
        var down = false
        for (h in asked) {
            when {
                // A run without a capture: the service was only prepared for it.
                h == null -> if (capture == null && pending == null) down = true
                h === capture -> down = true
                // An older capture this service no longer runs (already replaced): close it, keep the service.
                else -> (h as? RunningCapture)?.close()
            }
        }
        if (down) shutdown()
    }

    private fun foreground(projection: Boolean, notification: Notification = CastNotifications.connecting(this, MirrorService::class.java)): Boolean = runCatching {
        CastNotifications.ensureChannel(this)
        val type = if (projection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        startForeground(CastNotifications.ID_MIRROR, notification, type)
        true
    }.onFailure { Log.w(TAG, "startForeground", it) }.getOrDefault(false)

    /**
     * Runs the start request waiting, whichever intent woke the service ([media]: the one that asked for this command).
     */
    private fun begin(media: Boolean) {
        val req = pending
        pending = null
        if (req == null || req.result.isCompleted) {
            // The run gave up waiting (cancelled, replaced): nothing starts for nobody. A media start may be the first
            // this service hears of: it was started as a foreground one, which Android wants answered in any case.
            val running = capture
            if (media) foreground(running is ScreenCapture, shown ?: connecting(media = true))
            if (running == null && (req != null || media)) shutdown()
            return
        }
        // One capture at a time: the new one replaces the one before, which is closed here rather than by the
        // system, and whose late stop then leaves the new one alone.
        capture?.close()
        capture = null
        shown = null
        releaseLocks()
        val test = req.source == ScreenSource.Test
        val note = if (test) CastNotifications.testing(this, MirrorService::class.java) else connecting(media = req.grant == null)
        if (!foreground(projection = req.grant != null, note)) {
            req.result.complete(CastResult.Err(CastError.CaptureFailed("foreground service refused")))
            shutdown()
            return
        }
        val c = if (test) testCapture(req) else if (req.grant == null) mediaCapture(req) else screenCapture(req, req.grant)
        if (c == null) {
            shutdown()
            return
        }
        capture = c
        // Another app starting to play takes the keys' priority: they come back to the TV's session.
        c.onSoundStart = { scope.launch { keys.reassert() } }
        locks(req.keepScreenOn)
        // The test has no session to follow: its notification and its locks stay as they are for its half minute.
        if (!test) follow(media = req.grant == null)
        followVolume()
        if (!req.result.complete(CastResult.Ok(c))) {
            // Given up while the capture started.
            c.close()
            shutdown()
        }
    }

    private fun connecting(media: Boolean) = CastNotifications.connecting(this, MirrorService::class.java, media)

    /** The photos and videos chosen in Allcast; null when it cannot start (the request is then answered). */
    private fun mediaCapture(req: Pending): RunningCapture? = runCatching {
        MediaCapture(
            this, req.soundOnTv, req.quality, req.maxLines, PhotoLoader(contentResolver),
            CodecVideoOpener(contentResolver),
        )
    }.onFailure {
        Log.w(TAG, "media capture", it)
        req.result.complete(CastResult.Err(CastError.CaptureFailed("capture")))
    }.getOrNull()

    /** The test picture of « Tester ma TV »; null when it cannot start (the request is then answered). */
    private fun testCapture(req: Pending): RunningCapture? = runCatching { TestCapture(this, req.quality, req.maxLines) }.onFailure {
        Log.w(TAG, "test capture", it)
        req.result.complete(CastResult.Err(CastError.CaptureFailed("capture")))
    }.getOrNull()

    /** The projection [grant] allows, and its capture; null when it cannot start (the request is then answered). */
    private fun screenCapture(req: Pending, grant: ProjectionGrant): RunningCapture? {
        val data = grant.data
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = if (data == null) null else runCatching { mpm.getMediaProjection(grant.resultCode, data) }
            .onFailure { Log.w(TAG, "getMediaProjection", it) }.getOrNull()
        if (projection == null) {
            req.result.complete(CastResult.Err(CastError.CaptureFailed("no projection")))
            return null
        }
        val c = runCatching { ScreenCapture(
                this, projection, req.soundOnTv, req.quality, req.maxLines,
                app.settings.settings.map { it.galleryFullscreen },
                source = req.source,
                privateApps = app.settings.settings.map { it.privateApps },
            ) }
            .onFailure { Log.w(TAG, "capture", it) }.getOrNull()
        if (c == null) {
            runCatching { projection.stop() }
            req.result.complete(CastResult.Err(CastError.CaptureFailed("capture")))
        }
        return c
    }

    /** Keeps [what] awake: its wake lock is taken before the one held until now is let go. */
    @Suppress("DEPRECATION")
    private fun stayAwake(what: Awake) {
        if (what == awake) return
        val old = wake
        val pm = getSystemService(PowerManager::class.java)
        awake = what
        wake = runCatching {
            when (what) {
                Awake.Nothing -> null
                // A dim wake lock is the only way a service keeps the screen on (the capture stops when the screen locks).
                Awake.Screen -> pm?.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "allcast:mirror")
                // The screen may go off: the processor still runs the session (the sound, the TV's link, the attempts
                // to reach a lost TV), capped like the screen's lock.
                Awake.Processor -> pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "allcast:mirror:cpu")
            }?.apply { setReferenceCounted(false); acquire(MAX_WAKE_MS) }
        }.onFailure { Log.w(TAG, "wake lock", it) }.getOrNull()
        old?.let { runCatching { if (it.isHeld) it.release() } }
    }

    private fun locks(keepScreenOn: Boolean) {
        stayAwake(if (keepScreenOn) Awake.Screen else Awake.Processor)
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
        lowLatency = runCatching {
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "allcast:mirror:low-latency").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        // The high-performance mode does nothing from Android 14 on (the low-latency lock is what remains there).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            highPerf = runCatching {
                @Suppress("DEPRECATION")
                wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "allcast:mirror:high-perf").apply { setReferenceCounted(false); acquire() }
            }.getOrNull()
        }
    }

    /**
     * Keeps the notification in step with the session: posted when what it shows changes (MirrorNotice), its running
     * time being the notification's own chronometer. The locks follow the session too: all let go while the TV is lost
     * and no attempt runs (nor waits for the phone's Wi-Fi), and taken again with the next one, the user's
     * or not; the screen's becomes the processor's, or the reverse, when « Écran toujours allumé » changes. [media]:
     * photos and videos, which go on with the screen off whatever that setting says.
     */
    private fun follow(media: Boolean) {
        notifJob?.cancel()
        notifJob = scope.launch {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            MirrorNotice.follow(app.cast.session) { s ->
                app.cast.castDevice(s.deviceId)?.name
                    ?: app.discovery.snapshot.value.devices.firstOrNull { it.id == s.deviceId }?.name
                    ?: s.protocol.label
            }.collect { n ->
                val note = CastNotifications.mirroring(this@MirrorService, MirrorService::class.java, n, SystemClock.elapsedRealtime(), System.currentTimeMillis())
                shown = note
                nm?.notify(CastNotifications.ID_MIRROR, note)
            }
        }
        askJob?.cancel()
        askJob = scope.launch {
            // The TV is in use: the connection waits for the user's answer, maybe behind another app.
            var asked = false
            app.cast.busyQuestion.collect { q ->
                if ((q != null || asked) && app.cast.session.value == null) {
                    val note = if (q == null) connecting(media) else CastNotifications.asking(this@MirrorService, MirrorService::class.java, media, q)
                    getSystemService(android.app.NotificationManager::class.java)?.notify(CastNotifications.ID_MIRROR, note)
                }
                asked = q != null
            }
        }
        locksJob?.cancel()
        locksJob = scope.launch {
            val keepScreenOn = if (media) flowOf(false) else app.settings.settings.map { it.keepScreenOn }
            combine(app.cast.session, keepScreenOn) { s, on -> MirrorNotice.awake(s, on) }.distinctUntilChanged().collect { what ->
                stayAwake(what)
                // Every Wi-Fi lock: the low-latency one keeps the radio as busy as the high-performance one did.
                val on = what != Awake.Nothing
                listOfNotNull(lowLatency, highPerf).forEach { lock ->
                    runCatching { if (on && !lock.isHeld) lock.acquire() else if (!on && lock.isHeld) lock.release() }
                }
                Log.i(TAG, "kept awake: $what; Wi-Fi locks ${if (on) "held" else "let go (TV lost)"}")
            }
        }
    }

    /** The keys follow the TV's volume the core can drive (null: back on the phone). */
    private fun followVolume() {
        volumeJob?.cancel()
        volumeJob = scope.launch { app.cast.tvVolume.collect { keys.update(it) } }
    }

    private fun releaseLocks() {
        stayAwake(Awake.Nothing)
        listOfNotNull(lowLatency, highPerf).forEach { runCatching { if (it.isHeld) it.release() } }
        lowLatency = null
        highPerf = null
    }

    private fun shutdown() {
        notifJob?.cancel()
        locksJob?.cancel()
        askJob?.cancel()
        volumeJob?.cancel()
        keys.release()
        capture?.close()
        capture = null
        shown = null
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Not past a start asked meanwhile (a new session's): that one runs.
        stopSelf(lastStartId)
    }

    /**
     * Allcast swiped away from the recent apps. A cast that runs goes on (the service is in the foreground, the phone
     * stays quiet while its sound is on the TV); without one, the service ends now and gives the volume back, in case
     * the system ends the process next.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // The consent (or the sound's permission) being asked went with the task: nobody answers it any more, and the
        // next opening would ask it again by itself. First, while the service is in the foreground.
        app.cast.onConsent(null)
        if (capture == null && pending == null) {
            shutdown()
            PhoneSilencer.restoreNow()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        notifJob?.cancel()
        locksJob?.cancel()
        askJob?.cancel()
        volumeJob?.cancel()
        keys.release()
        capture?.close()
        capture = null
        releaseLocks()
        pending?.result?.complete(CastResult.Err(CastError.CaptureFailed("service destroyed")))
        pending = null
        scope.cancel()
        // No capture runs any more: the volume comes back now, even one a lost hold kept quiet.
        PhoneSilencer.restoreNow()
        super.onDestroy()
    }

    private class Pending(
        /** Null: a cast of photos and videos, or the test picture ([source]), without a projection. */
        val grant: ProjectionGrant?,
        val source: ScreenSource,
        val soundOnTv: Boolean,
        val quality: Quality,
        val maxLines: Int,
        val keepScreenOn: Boolean,
        val result: CompletableDeferred<CastResult<CaptureHandle>>,
    )

    companion object {
        private const val TAG = "AllcastMirror"
        private const val ACTION_PREPARE = "com.allcast.action.MIRROR_PREPARE"
        private const val ACTION_START = "com.allcast.action.MIRROR_START"
        private const val ACTION_START_MEDIA = "com.allcast.action.MIRROR_START_MEDIA"
        private const val ACTION_START_TEST = "com.allcast.action.MIRROR_START_TEST"
        private const val ACTION_SHUTDOWN = "com.allcast.action.MIRROR_SHUTDOWN"
        private const val MAX_WAKE_MS = 12 * 60 * 60 * 1000L

        /** The start request handed to the service (same process). */
        @Volatile private var pending: Pending? = null

        /** The captures [stop] was asked for (null: a run without one), until the service reads them. */
        private val stops = ArrayList<CaptureHandle?>()

        /** Starts the service as a connected-device service, before the consent dialog (Allcast is on screen). */
        fun prepare(context: Context) {
            runCatching { context.startForegroundService(Intent(context, MirrorService::class.java).setAction(ACTION_PREPARE)) }
                .onFailure { Log.w(TAG, "prepare", it) }
        }

        /** Starts the capture with [grant]; the handle once the projection runs. */
        suspend fun start(
            context: Context,
            grant: ProjectionGrant,
            source: ScreenSource,
            soundOnTv: Boolean,
            quality: Quality,
            maxLines: Int,
            keepScreenOn: Boolean,
        ): CastResult<CaptureHandle> =
            launch(context, ACTION_START, Pending(grant, source, soundOnTv, quality, maxLines, keepScreenOn, CompletableDeferred()))

        /**
         * Starts a cast of the photos and videos chosen in Allcast (Allcast is on screen); the handle once it runs. The
         * phone's screen may go off: the cast goes on.
         */
        suspend fun startMedia(context: Context, soundOnTv: Boolean, quality: Quality, maxLines: Int): CastResult<CaptureHandle> =
            launch(context, ACTION_START_MEDIA, Pending(null, ScreenSource.Media, soundOnTv, quality, maxLines, keepScreenOn = false, CompletableDeferred()))

        /** Starts « Tester ma TV » (Allcast is on screen); the screen stays on, the test ends when the phone locks. */
        suspend fun startTest(context: Context, quality: Quality, maxLines: Int): CastResult<CaptureHandle> =
            launch(context, ACTION_START_TEST, Pending(null, ScreenSource.Test, soundOnTv = false, quality, maxLines, keepScreenOn = true, CompletableDeferred()))

        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun launch(context: Context, action: String, request: Pending): CastResult<CaptureHandle> {
            val result = request.result
            pending?.result?.complete(CastResult.Err(CastError.CaptureFailed("replaced")))
            pending = request
            val started = runCatching { context.startForegroundService(Intent(context, MirrorService::class.java).setAction(action)) }
            if (started.isFailure) {
                pending = null
                return CastResult.Err(CastError.CaptureFailed("service: ${started.exceptionOrNull()}"))
            }
            return try {
                result.await()
            } catch (c: CancellationException) {
                // The run is gone: the service must not start a capture for it, or must close the one it started.
                if (!result.complete(CastResult.Err(CastError.CaptureFailed("cancelled")))) {
                    (result.getCompleted() as? CastResult.Ok)?.value?.let { stop(context, it) }
                }
                throw c
            }
        }

        /** Stops [capture] (null: the run had none) and the service once it runs no other one ([stopRequested]). */
        fun stop(context: Context, capture: CaptureHandle?) {
            synchronized(stops) { stops += capture }
            runCatching { context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_SHUTDOWN)) }
                .onFailure {
                    Log.w(TAG, "stop", it)
                    // The service cannot be reached: close the capture from here at least.
                    (capture as? RunningCapture)?.close()
                }
        }
    }
}
