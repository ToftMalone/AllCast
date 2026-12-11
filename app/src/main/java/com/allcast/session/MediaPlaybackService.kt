package com.allcast.session

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.allcast.AllcastApplication
import com.allcast.model.MediaType
import com.allcast.model.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground service (`mediaPlayback`) while the phone's media plays on a TV: the phone serves the file and controls
 * the renderer, so the process must stay. It holds a platform MediaSession (lock screen and shade controls, the
 * volume keys set the TV's volume when the protocol exposes it) and the media notification.
 */
class MediaPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: MediaSession? = null
    private var volume: VolumeProvider? = null
    private val app get() = application as AllcastApplication

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CastNotifications.ensureChannel(this)
        session = MediaSession(this, "allcast").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (app.cast.player.value?.playing == false) app.cast.togglePlay() }
                override fun onPause() { if (app.cast.player.value?.playing == true) app.cast.togglePlay() }
                override fun onStop() = app.cast.stopPlayback()
                override fun onSeekTo(pos: Long) = app.cast.seekTo(pos)
            })
            isActive = true
        }
        scope.launch { app.cast.player.collect { p -> if (p == null) shutdown() else update(p) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CastNotifications.ACTION_TOGGLE_PLAY -> app.cast.togglePlay()
            CastNotifications.ACTION_STOP_MEDIA -> app.cast.stopPlayback()
            ACTION_STOP -> shutdown()
            else -> {
                val p = app.cast.player.value
                if (p != null) update(p)
                else {
                    // Started for a player that is already gone: a service started this way must still go to the
                    // foreground before it stops.
                    runCatching {
                        startForeground(CastNotifications.ID_MEDIA, CastNotifications.connecting(this, MediaPlaybackService::class.java), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    }
                    shutdown()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun update(p: PlayerState) {
        val s = session ?: return
        val now = SystemClock.elapsedRealtime()
        val state = when {
            p.buffering -> PlaybackState.STATE_BUFFERING
            p.playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val timed = p.item.type != MediaType.Photo
        s.setPlaybackState(
            PlaybackState.Builder()
                .setState(state, p.position(now), if (p.playing) 1f else 0f, now)
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        (if (timed) PlaybackState.ACTION_SEEK_TO else 0L),
                )
                .build(),
        )
        s.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, p.item.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, p.item.subtitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (timed) p.durationMs else 0)
                .build(),
        )
        // The volume keys set the TV's volume (the core ignores them when the protocol has no volume).
        val level = (p.volume * VOLUME_STEPS).roundToInt()
        val v = volume
        if (v == null) {
            volume = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, level) {
                override fun onSetVolumeTo(volume: Int) {
                    app.cast.setVolume(volume.toFloat() / VOLUME_STEPS)
                }
                override fun onAdjustVolume(direction: Int) {
                    val cur = app.cast.player.value?.volume ?: return
                    app.cast.setVolume(cur + direction.toFloat() / VOLUME_STEPS)
                }
            }.also { s.setPlaybackToRemote(it) }
        } else if (v.currentVolume != level) {
            v.currentVolume = level
        }
        val name = app.discovery.snapshot.value.devices.firstOrNull { it.id == p.deviceId }?.name ?: p.protocol.label
        val n = CastNotifications.media(this, MediaPlaybackService::class.java, p, name, s.sessionToken)
        runCatching { startForeground(CastNotifications.ID_MEDIA, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) }
            .onFailure {
                Log.w(TAG, "startForeground", it)
                getSystemService(NotificationManager::class.java)?.notify(CastNotifications.ID_MEDIA, n)
            }
    }

    private fun shutdown() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AllcastMedia"
        private const val ACTION_STOP = "com.allcast.action.MEDIA_SHUTDOWN"
        private const val VOLUME_STEPS = 20

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, MediaPlaybackService::class.java)) }
                .onFailure { Log.w(TAG, "start", it) }
        }

        fun stop(context: Context) {
            runCatching { context.startService(Intent(context, MediaPlaybackService::class.java).setAction(ACTION_STOP)) }
        }
    }
}
