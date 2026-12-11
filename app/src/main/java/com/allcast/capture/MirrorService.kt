package com.allcast.capture

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.allcast.AllcastApplication
import com.allcast.cast.CaptureHandle
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.ProjectionGrant
import com.allcast.data.Quality
import com.allcast.model.ScreenSource
import com.allcast.session.CastNotifications
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The foreground service of a mirroring session (docs/research/android-platform.md §2.4):
 * - [prepare]: started as a `connectedDevice` service while Allcast is on screen, before the consent dialog (the
 *   single-app picker brings another app to the front, and a service may not start from the background);
 * - [start]: with the consent, promoted to `mediaProjection|connectedDevice`, then the projection and the
 *   [ScreenCapture] are created (in this order, as Android 14 requires);
 * - keeps the screen on (the « Garder l’écran allumé » setting) and the Wi-Fi awake (low latency, high performance);
 * - shows the ongoing notification, whose Pause and Arrêter drive the session through the controller;
 * - [stop]: everything ends, the volume is given back.
 */
class MirrorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var capture: ScreenCapture? = null
    private var wake: PowerManager.WakeLock? = null
    private val wifiLocks = ArrayList<WifiManager.WifiLock>()
    private var notifJob: Job? = null

    private val app get() = application as AllcastApplication

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREPARE -> foreground(projection = false)
            ACTION_START -> begin()
            CastNotifications.ACTION_PAUSE -> app.cast.togglePause()
            CastNotifications.ACTION_STOP -> {
                app.cast.cancelConnect()
                app.cast.stopSession()
                if (capture == null) shutdown()
            }
            ACTION_STOP -> shutdown()
            null -> shutdown() // Restarted by the system after the process died: there is no session to go on with.
        }
        return START_NOT_STICKY
    }

    private fun foreground(projection: Boolean): Boolean = runCatching {
        CastNotifications.ensureChannel(this)
        val type = if (projection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        startForeground(CastNotifications.ID_MIRROR, CastNotifications.connecting(this, MirrorService::class.java), type)
        true
    }.onFailure { Log.w(TAG, "startForeground", it) }.getOrDefault(false)

    private fun begin() {
        val req = pending ?: return
        pending = null
        if (!foreground(projection = true)) {
            req.result.complete(CastResult.Err(CastError.CaptureFailed("foreground service refused")))
            shutdown()
            return
        }
        val data = req.grant.data
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = if (data == null) null else runCatching { mpm.getMediaProjection(req.grant.resultCode, data) }
            .onFailure { Log.w(TAG, "getMediaProjection", it) }.getOrNull()
        if (projection == null) {
            req.result.complete(CastResult.Err(CastError.CaptureFailed("no projection")))
            shutdown()
            return
        }
        val c = runCatching { ScreenCapture(this, projection, req.soundOnTv, req.quality, req.maxLines) }
            .onFailure { Log.w(TAG, "capture", it) }.getOrNull()
        if (c == null) {
            runCatching { projection.stop() }
            req.result.complete(CastResult.Err(CastError.CaptureFailed("capture")))
            shutdown()
            return
        }
        capture = c
        locks(req.keepScreenOn)
        follow()
        req.result.complete(CastResult.Ok(c))
    }

    @Suppress("DEPRECATION")
    private fun locks(keepScreenOn: Boolean) {
        if (keepScreenOn) {
            // A dim wake lock is the only way a service keeps the screen on (the capture stops when the screen locks).
            wake = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "allcast:mirror")
                ?.apply { setReferenceCounted(false); acquire(MAX_WAKE_MS) }
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
        for (mode in intArrayOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)) {
            runCatching { wm.createWifiLock(mode, "allcast:mirror:$mode").apply { setReferenceCounted(false); acquire() } }
                .onSuccess { wifiLocks += it }
        }
    }

    /** Keeps the notification in step with the session (once a second while it shows a running clock). */
    private fun follow() {
        notifJob?.cancel()
        notifJob = scope.launch {
            app.cast.session.collectLatest { s ->
                if (s == null) return@collectLatest
                val name = app.cast.browserDevice?.takeIf { it.id == s.deviceId }?.name
                    ?: app.discovery.snapshot.value.devices.firstOrNull { it.id == s.deviceId }?.name ?: s.protocol.label
                val nm = getSystemService(android.app.NotificationManager::class.java)
                while (true) {
                    nm?.notify(CastNotifications.ID_MIRROR, CastNotifications.mirroring(this@MirrorService, MirrorService::class.java, s, name, SystemClock.elapsedRealtime()))
                    if (s.pausedSince != null) break
                    delay(1_000)
                }
            }
        }
    }

    private fun shutdown() {
        notifJob?.cancel()
        capture?.close()
        capture = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        wifiLocks.forEach { runCatching { if (it.isHeld) it.release() } }
        wifiLocks.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        capture?.close()
        capture = null
        wake?.let { if (it.isHeld) it.release() }
        wifiLocks.forEach { runCatching { if (it.isHeld) it.release() } }
        pending?.result?.complete(CastResult.Err(CastError.CaptureFailed("service destroyed")))
        pending = null
        scope.cancel()
        super.onDestroy()
    }

    private class Pending(
        val grant: ProjectionGrant,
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
        private const val ACTION_STOP = "com.allcast.action.MIRROR_SHUTDOWN"
        private const val MAX_WAKE_MS = 12 * 60 * 60 * 1000L

        /** The start request handed to the service (same process). */
        @Volatile private var pending: Pending? = null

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
        ): CastResult<CaptureHandle> {
            val result = CompletableDeferred<CastResult<CaptureHandle>>()
            pending?.result?.complete(CastResult.Err(CastError.CaptureFailed("replaced")))
            pending = Pending(grant, source, soundOnTv, quality, maxLines, keepScreenOn, result)
            val started = runCatching { context.startForegroundService(Intent(context, MirrorService::class.java).setAction(ACTION_START)) }
            if (started.isFailure) {
                pending = null
                return CastResult.Err(CastError.CaptureFailed("service: ${started.exceptionOrNull()}"))
            }
            return result.await()
        }

        fun stop(context: Context) {
            pending?.result?.complete(CastResult.Err(CastError.CaptureFailed("stopped")))
            pending = null
            runCatching { context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_STOP)) }
        }
    }
}
