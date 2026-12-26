package com.allcast.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Icon
import androidx.compose.ui.graphics.toArgb
import com.allcast.AllcastApplication
import com.allcast.MainActivity
import com.allcast.R
import com.allcast.cast.BusyQuestion
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.ui.components.glyph
import com.allcast.ui.device.busyText
import com.allcast.ui.home.deviceGlyph
import com.allcast.ui.theme.ProtocolColorsDark
import com.allcast.ui.theme.ProtocolColorsLight
import com.allcast.util.clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

/**
 * The ongoing cast notification (design/spec/04 §5.4): « Diffusion de l’écran en cours » (or « Diffusion de photos et vidéos »), « Sur <TV> » with the running
 * time (the notification's chronometer), Pause (Reprendre) and Arrêter, and the device's glyph on its protocol's
 * container as the large icon. Its title follows the state: paused (by the user, a call, the lock screen or the heat,
 * which the text says), reconnecting, lost (Se reconnecter and Arrêter; the text says when the cast waits for the
 * phone's Wi-Fi). It stays until « Arrêter ». Tapping it opens Allcast on the session.
 */
object CastNotifications {
    const val CHANNEL = "cast"
    const val ID_MIRROR = 41

    const val ACTION_PAUSE = "com.allcast.action.PAUSE"
    const val ACTION_STOP = "com.allcast.action.STOP"
    const val ACTION_RECONNECT = "com.allcast.action.RECONNECT"

    /** MainActivity opens this page when started from the notification or the tile. */
    const val EXTRA_OPEN = "com.allcast.extra.OPEN"
    const val OPEN_SESSION = "session"
    const val OPEN_HOME = "home"
    /** The update window (update/UpdateWatch.kt). */
    const val OPEN_UPDATE = "update"

    /**
     * Goes with [EXTRA_OPEN] in Allcast's own intents (the notification, the tile): another app that starts MainActivity
     * cannot know it, so its [EXTRA_OPEN] is ignored. Random for each process, in memory only.
     */
    const val EXTRA_OPEN_TOKEN = "com.allcast.extra.OPEN_TOKEN"
    val openToken: String = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Adds the page to open, with this process's [openToken]. */
    fun withPage(intent: Intent, page: String): Intent = intent.putExtra(EXTRA_OPEN, page).putExtra(EXTRA_OPEN_TOKEN, openToken)

    /** The page [page] asks for when [token] is this process's own, else null (another app's intent, an old one). */
    fun pageToOpen(page: String?, token: String?): String? =
        page?.takeIf { token != null && java.security.MessageDigest.isEqual(token.toByteArray(), openToken.toByteArray()) }

    /**
     * Creates the channel, or renames it in the current language (the phone's language may have changed since): on an
     * existing channel, Android updates only its name and description and keeps the user's settings.
     */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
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
            .apply { if (page != null) withPage(this, page) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, service: Class<*>, action: String): PendingIntent =
        PendingIntent.getService(context, action.hashCode(), Intent(context, service).setAction(action), PendingIntent.FLAG_IMMUTABLE)

    private fun color(context: Context) = context.getColor(R.color.notification_accent)

    /** What is cast. A photo or a video is never named: the lock screen shows this. */
    private fun castTitle(media: Boolean) = if (media) R.string.cast_notif_title_media else R.string.settings_notif_title_screen

    /** While connecting (before the session is live). [media]: a cast of photos and videos. */
    fun connecting(context: Context, service: Class<*>, media: Boolean = false): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setColor(color(context))
            .setContentTitle(context.getString(castTitle(media)))
            .setContentText(context.getString(R.string.cast_notif_connecting))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(context, OPEN_SESSION))
            .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP)).build())
            .build()

    /** « Tester ma TV », from its start to its end: never a cast in progress. A tap comes back to its page. */
    fun testing(context: Context, service: Class<*>): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setColor(color(context))
            .setContentTitle(context.getString(R.string.tv_test_notif_title))
            .setContentText(context.getString(R.string.tv_test_notif_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(context, null))
            .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP)).build())
            .build()

    /**
     * While connecting, the TV in use by somebody and the question open in Allcast ([question]), which may be behind
     * another app (a single app shared): a tap opens it.
     */
    fun asking(context: Context, service: Class<*>, media: Boolean, question: BusyQuestion): Notification {
        val text = busyText(question, R.string.busy_notif_app, R.string.busy_notif)
        return Notification.Builder.recoverBuilder(context, connecting(context, service, media))
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).build()
    }

    /**
     * A mirroring session, as [notice] says. [nowRealtime] (elapsedRealtime) and [nowWall] (currentTimeMillis) place the
     * notification's own chronometer, which runs the clock while the session is live: the notification is posted
     * again only when [notice] changes, never once a second.
     */
    fun mirroring(context: Context, service: Class<*>, notice: MirrorNotice, nowRealtime: Long, nowWall: Long): Notification {
        val name = notice.deviceName
        val privateApp = notice.status == SessionStatus.Paused && notice.reason == PauseReason.Private
        val title = when {
            notice.status == SessionStatus.Lost && notice.retrying -> R.string.cast_notif_title_reconnecting
            notice.status == SessionStatus.Lost -> R.string.cast_notif_title_lost
            privateApp -> R.string.cast_private_hidden
            notice.status == SessionStatus.Paused -> R.string.cast_notif_title_paused
            else -> castTitle(notice.media)
        }
        val text = when (notice.status) {
            SessionStatus.Lost -> context.getString(if (notice.awaitsWifi) R.string.cast_notif_lost_wifi else R.string.cast_notif_lost, name)
            SessionStatus.Paused -> when (notice.reason) {
                PauseReason.Call -> context.getString(R.string.cast_notif_paused_call, name)
                PauseReason.Locked -> context.getString(R.string.cast_notif_paused_locked, name)
                PauseReason.Heat -> context.getString(R.string.cast_notif_paused_heat, name)
                PauseReason.Hidden -> context.getString(R.string.cast_notif_paused_hidden, name)
                PauseReason.Private -> notice.privateApp?.let { context.getString(R.string.cast_notif_private, name, it) }
                    ?: context.getString(R.string.cast_notif_on, name)
                else -> context.getString(R.string.cast_notif_paused_user, name, clock(notice.frozenMs ?: 0))
            }
            else -> context.getString(R.string.cast_notif_on, name)
        }
        val stop = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP),
        ).build()
        val first = when {
            notice.status == SessionStatus.Lost -> Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_notif_play),
                context.getString(R.string.cast_notif_reconnect),
                action(context, service, ACTION_RECONNECT),
            ).build()
            !notice.canToggle -> null
            else -> {
                val paused = notice.status == SessionStatus.Paused
                Notification.Action.Builder(
                    Icon.createWithResource(context, if (paused) R.drawable.ic_notif_play else R.drawable.ic_notif_pause),
                    context.getString(if (paused) R.string.settings_notif_resume else R.string.settings_notif_pause),
                    action(context, service, ACTION_PAUSE),
                ).build()
            }
        }
        val base = notice.clockBase
        val large = notice.protocol?.let { p ->
            val device = (context.applicationContext as? AllcastApplication)?.cast?.castDevice(notice.deviceId)
            largeIcon(context, device?.let { deviceGlyph(it, p) } ?: p.glyph, p)
        }
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setColor(color(context))
            .setContentTitle(context.getString(title))
            .setContentText(text)
            .apply { if (large != null) setLargeIcon(large) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (base != null) {
                    setShowWhen(true)
                    setUsesChronometer(true)
                    setWhen(nowWall - (nowRealtime - base))
                } else {
                    setShowWhen(false)
                }
            }
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(context, OPEN_SESSION))
            .apply { first?.let { addAction(it) } }
            .addAction(stop)
            .apply {
                // A lock screen that hides sensitive content (Android's lock screen setting) gets the version that
                // does not name the private app; one set to show all content shows the full one.
                if (privateApp && notice.privateApp != null) {
                    setVisibility(Notification.VISIBILITY_PRIVATE)
                    setPublicVersion(mirroring(context, service, notice.copy(privateApp = null), nowRealtime, nowWall))
                }
            }
            .build()
    }

    /**
     * The large icon (spec 04 §5.4): [glyph] (FILL 1, 26 dp) in the on-container colour of [protocol], on its container,
     * 48 dp with radius 14, in the system's light or dark scheme. Null if the bitmap cannot be drawn.
     */
    private fun largeIcon(context: Context, glyph: String, protocol: Protocol): Icon? = runCatching {
        val d = context.resources.displayMetrics.density
        val size = (48 * d).roundToInt()
        val roles = (if (context.resources.configuration.isNightModeActive) ProtocolColorsDark else ProtocolColorsLight)[protocol]
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = roles.container.toArgb() }
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), 14 * d, 14 * d, fill)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = roles.onContainer.toArgb()
            typeface = context.resources.getFont(R.font.material_symbols_rounded)
            fontVariationSettings = "'FILL' 1"
            textSize = 26 * d
            textAlign = Paint.Align.CENTER
        }
        // A Material Symbols glyph fills the em square above the baseline: the baseline goes half an em below the centre.
        canvas.drawText(glyph, size / 2f, (size + ink.textSize) / 2f, ink)
        Icon.createWithBitmap(bitmap)
    }.getOrNull()
}

/** What a cast keeps awake on the phone ([MirrorNotice.awake]). */
enum class Awake { Nothing, Processor, Screen }

/**
 * What the mirroring notification shows of a session, and nothing else: the service posts it again only when this
 * changes (a pause, a loss, the attempts to reconnect or the wait for the Wi-Fi starting or ending, the TV's name), not
 * when the figures or the attempt's number do.
 */
data class MirrorNotice(
    val deviceName: String,
    /** Live (Protected shows the same), Paused or Lost. */
    val status: SessionStatus,
    val reason: PauseReason?,
    /** elapsedRealtime the running clock counts from, null when it does not run (paused, lost). */
    val clockBase: Long?,
    /** The time shown, frozen, while paused; else null. */
    val frozenMs: Long?,
    /** Lost while Allcast tries to reconnect on its own (« Reconnexion… »). */
    val retrying: Boolean = false,
    /** Lost while Allcast waits for the phone's Wi-Fi to try again on its own ([ScreenSession.awaitsWifi]). */
    val awaitsWifi: Boolean = false,
    /** The device and protocol of the session, for the large icon. */
    val deviceId: String? = null,
    val protocol: Protocol? = null,
    /** The private app in front (its label), while a private app holds the pause; never on the lock screen's version. */
    val privateApp: String? = null,
    /** Pause / Reprendre is offered: [ScreenSession.canTogglePause], the session page's own rule. */
    val canToggle: Boolean = false,
    /** A cast of photos and videos, not of the screen. */
    val media: Boolean = false,
) {

    companion object {
        fun of(session: ScreenSession, deviceName: String): MirrorNotice {
            val status = if (session.status == SessionStatus.Protected) SessionStatus.Live else session.status
            val since = session.pausedSince
            return MirrorNotice(
                deviceName,
                status,
                if (status == SessionStatus.Paused) session.pauseReason else null,
                if (status == SessionStatus.Live && since == null) session.startedAt + session.pausedTotalMs else null,
                if (status == SessionStatus.Paused && since != null) session.elapsed(since) else null,
                retrying = status == SessionStatus.Lost && session.retry > 0,
                awaitsWifi = status == SessionStatus.Lost && session.awaitsWifi,
                deviceId = session.deviceId,
                protocol = session.protocol,
                privateApp = if (status == SessionStatus.Paused && session.pauseReason == PauseReason.Private) session.privateApp else null,
                canToggle = session.canTogglePause,
                media = session.isMedia,
            )
        }

        /** The notices to post for [sessions]: one per change, none while there is no session. */
        fun follow(sessions: Flow<ScreenSession?>, name: (ScreenSession) -> String): Flow<MirrorNotice> =
            sessions.filterNotNull().map { of(it, name(it)) }.distinctUntilChanged()

        /**
         * Whether [session] sends, or is about to (null: it is being connected): not once the reconnection attempts
         * after a loss are over (nothing is encoded or sent until the user reconnects). While the cast waits for the
         * phone's Wi-Fi ([ScreenSession.awaitsWifi], ten minutes at most), it is about to: asleep, the phone would hear the
         * return late, and once locked, Android 15 QPR1 and later end the capture of the screen.
         */
        fun sending(session: ScreenSession?): Boolean =
            !(session?.status == SessionStatus.Lost && session.retry == 0 && !session.awaitsWifi)

        /** What [session] keeps awake while it sends: the screen when [keepScreenOn], else the processor only. */
        fun awake(session: ScreenSession?, keepScreenOn: Boolean): Awake = when {
            !sending(session) -> Awake.Nothing
            keepScreenOn -> Awake.Screen
            else -> Awake.Processor
        }
    }
}
