package com.allcast.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.session.MediaSession
import com.allcast.MainActivity
import com.allcast.R
import com.allcast.model.PlayerState
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.util.clock

/**
 * The ongoing cast notification (design/spec/04 §5.4): « Diffusion de l’écran en cours », « Sur <TV> · 12:47 », Pause
 * (Reprendre) and Arrêter; for media, the platform media style with the title and the same two actions. It stays until
 * « Arrêter ». Tapping it opens Allcast on the session or the player.
 */
object CastNotifications {
    const val CHANNEL = "cast"
    const val ID_MIRROR = 41
    const val ID_MEDIA = 42

    const val ACTION_PAUSE = "com.allcast.action.PAUSE"
    const val ACTION_STOP = "com.allcast.action.STOP"
    const val ACTION_TOGGLE_PLAY = "com.allcast.action.TOGGLE_PLAY"
    const val ACTION_STOP_MEDIA = "com.allcast.action.STOP_MEDIA"

    /** MainActivity opens this page when started from the notification or the tile. */
    const val EXTRA_OPEN = "com.allcast.extra.OPEN"
    const val OPEN_SESSION = "session"
    const val OPEN_PLAYER = "player"
    const val OPEN_HOME = "home"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.settings_notif_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.settings_notif_channel_desc)
                setShowBadge(false)
            },
        )
    }

    fun openApp(context: Context, page: String?): PendingIntent = PendingIntent.getActivity(
        context, page.hashCode(),
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply { if (page != null) putExtra(EXTRA_OPEN, page) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, service: Class<*>, action: String): PendingIntent =
        PendingIntent.getService(context, action.hashCode(), Intent(context, service).setAction(action), PendingIntent.FLAG_IMMUTABLE)

    private fun color(context: Context) = context.getColor(R.color.notification_accent)

    /** While connecting (before the session is live). */
    fun connecting(context: Context, service: Class<*>): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setColor(color(context))
            .setContentTitle(context.getString(R.string.settings_notif_title_screen))
            .setContentText(context.getString(R.string.cast_notif_connecting))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(context, OPEN_SESSION))
            .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP)).build())
            .build()

    /** A mirroring session, [now] elapsedRealtime. */
    fun mirroring(context: Context, service: Class<*>, session: ScreenSession, deviceName: String, now: Long): Notification {
        val paused = session.status == SessionStatus.Paused
        val text = when (session.status) {
            SessionStatus.Lost -> context.getString(R.string.cast_notif_lost, deviceName)
            else -> context.getString(R.string.settings_notif_text, deviceName, clock(session.elapsed(now)))
        }
        val pause = Notification.Action.Builder(
            Icon.createWithResource(context, if (paused) R.drawable.ic_notif_play else R.drawable.ic_notif_pause),
            context.getString(if (paused) R.string.settings_notif_resume else R.string.settings_notif_pause),
            action(context, service, ACTION_PAUSE),
        ).build()
        val stop = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP),
        ).build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setColor(color(context))
            .setContentTitle(context.getString(R.string.settings_notif_title_screen))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(context, OPEN_SESSION))
            .apply { if (session.status != SessionStatus.Lost) addAction(pause) }
            .addAction(stop)
            .build()
    }

    /** Media playing on a TV (the media playback service's notification). */
    fun media(context: Context, service: Class<*>, player: PlayerState, deviceName: String, token: MediaSession.Token): Notification {
        val play = Notification.Action.Builder(
            Icon.createWithResource(context, if (player.playing) R.drawable.ic_notif_pause else R.drawable.ic_notif_play),
            context.getString(if (player.playing) R.string.settings_notif_pause else R.string.settings_notif_resume),
            action(context, service, ACTION_TOGGLE_PLAY),
        ).build()
        val stop = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP_MEDIA),
        ).build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setColor(color(context))
            .setContentTitle(player.item.title)
            .setContentText(context.getString(R.string.cast_notif_media_text, deviceName))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(openApp(context, OPEN_PLAYER))
            .addAction(play)
            .addAction(stop)
            .setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1))
            .build()
    }
}
