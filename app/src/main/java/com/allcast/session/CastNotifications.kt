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
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.model.TvLinkState
import com.allcast.ui.device.shortName
import com.allcast.ui.components.glyph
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
 * The ongoing cast notification (design/spec/04 §5.4): « Diffusion de l’écran en cours », « Sur <TV> » with the running
 * time (the notification's chronometer), Pause (Reprendre) and Arrêter, and the device's glyph on its protocol's
 * container as the large icon. Its title follows the state: paused (by the user, a call, the lock screen or the heat,
 * which the text says), reconnecting, lost (Se reconnecter and Arrêter). It stays until « Arrêter ». Tapping it opens
 * Allcast on the session.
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

    /**
     * A mirroring session, as [notice] says. [nowRealtime] (elapsedRealtime) and [nowWall] (currentTimeMillis) place the
     * notification's own chronometer, which runs the clock while the session is live: the notification is posted
     * again only when [notice] changes, never once a second.
     */
    fun mirroring(context: Context, service: Class<*>, notice: MirrorNotice, nowRealtime: Long, nowWall: Long): Notification {
        val name = names(context, notice.names)
        val privateApp = notice.status == SessionStatus.Paused && notice.reason == PauseReason.Private
        val title = when {
            notice.status == SessionStatus.Lost && notice.retrying -> R.string.cast_notif_title_reconnecting
            notice.status == SessionStatus.Lost -> R.string.cast_notif_title_lost
            privateApp -> R.string.cast_notif_title_private
            notice.status == SessionStatus.Paused -> R.string.cast_notif_title_paused
            else -> R.string.settings_notif_title_screen
        }
        val text = when (notice.status) {
            SessionStatus.Lost -> context.getString(R.string.cast_notif_lost, name)
            SessionStatus.Paused -> when (notice.reason) {
                PauseReason.Call -> context.getString(R.string.cast_notif_paused_call, name)
                PauseReason.Locked -> context.getString(R.string.cast_notif_paused_locked, name)
                PauseReason.Heat -> context.getString(R.string.cast_notif_paused_heat, name)
                PauseReason.Hidden -> context.getString(R.string.cast_notif_paused_hidden, name)
                PauseReason.Private -> notice.privateApp?.let { context.getString(R.string.cast_notif_private, name, it) }
                    ?: context.getString(R.string.cast_notif_private_unnamed, name)
                else -> context.getString(R.string.cast_notif_paused_user, name, clock(notice.frozenMs ?: 0))
            }
            else -> when {
                notice.oneLost != null && notice.oneRetrying -> context.getString(R.string.cast_notif_one_reconnecting, name, notice.oneLost)
                notice.oneLost != null -> context.getString(R.string.cast_notif_one_lost, name, notice.oneLost)
                else -> context.getString(R.string.cast_notif_on, name)
            }
        }
        val stop = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_notif_stop), context.getString(R.string.settings_notif_stop), action(context, service, ACTION_STOP),
        ).build()
        val reconnect = notice.status == SessionStatus.Lost || (notice.oneLost != null && !notice.oneRetrying)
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
            .apply {
                // One of two TVs lost, its attempts over: « Se reconnecter » next to Pause.
                if (reconnect && notice.status != SessionStatus.Lost) {
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_play),
                            context.getString(R.string.cast_notif_reconnect),
                            action(context, service, ACTION_RECONNECT),
                        ).build(),
                    )
                }
            }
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

    /** One TV's name as is, two TVs' short names joined (« TV du salon + Cuisine »). */
    fun names(context: Context, names: List<String>): String =
        if (names.size >= 2) context.getString(R.string.cast_names_two, shortName(names[0]), shortName(names[1])) else names.firstOrNull().orEmpty()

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

/**
 * What the mirroring notification shows of a session, and nothing else: the service posts it again only when this
 * changes (a pause, a loss, the attempts to reconnect starting or ending, the TV's name), not when the figures or the
 * attempt's number do.
 */
data class MirrorNotice(
    /** The TVs' names, the first TV first (one or two). */
    val names: List<String>,
    /** Live (Protected shows the same), Paused or Lost. */
    val status: SessionStatus,
    val reason: PauseReason?,
    /** elapsedRealtime the running clock counts from, null when it does not run (paused, lost). */
    val clockBase: Long?,
    /** The time shown, frozen, while paused; else null. */
    val frozenMs: Long?,
    /** Lost while Allcast tries to reconnect on its own (« Reconnexion… »). */
    val retrying: Boolean = false,
    /** The device and protocol of the session, for the large icon. */
    val deviceId: String? = null,
    val protocol: Protocol? = null,
    /** The private app in front (its label), while a private app holds the pause; never on the lock screen's version. */
    val privateApp: String? = null,
    /** With two TVs, the one lost while the other goes on (its short name), and whether it is being reconnected. */
    val oneLost: String? = null,
    val oneRetrying: Boolean = false,
) {
    /**
     * Pause / Reprendre is offered: not while lost, nor while the lock screen, the heat, a hidden app or a private app
     * holds the pause.
     */
    val canToggle: Boolean
        get() = status != SessionStatus.Lost && (status != SessionStatus.Paused || reason == PauseReason.User || reason == PauseReason.Call)

    companion object {
        fun of(session: ScreenSession, deviceName: String): MirrorNotice = of(session, listOf(deviceName))

        /** [names]: the session's TVs' names, in the order of ScreenSession.tvs. */
        fun of(session: ScreenSession, names: List<String>): MirrorNotice {
            val status = if (session.status == SessionStatus.Protected) SessionStatus.Live else session.status
            val since = session.pausedSince
            val lostIndex = if (status == SessionStatus.Lost || session.tvs.size < 2) -1 else session.tvs.indexOfFirst { it.link == TvLinkState.Lost }
            val lost = session.tvs.getOrNull(lostIndex)
            return MirrorNotice(
                names,
                status,
                if (status == SessionStatus.Paused) session.pauseReason else null,
                if (status == SessionStatus.Live && since == null) session.startedAt + session.pausedTotalMs else null,
                if (status == SessionStatus.Paused && since != null) session.elapsed(since) else null,
                retrying = status == SessionStatus.Lost && session.retrying,
                deviceId = session.deviceId,
                protocol = session.protocol,
                privateApp = if (status == SessionStatus.Paused && session.pauseReason == PauseReason.Private) session.privateApp else null,
                oneLost = lost?.let { names.getOrNull(lostIndex)?.let(::shortName) ?: it.deviceId },
                oneRetrying = lost != null && lost.retry > 0,
            )
        }

        /** The notices to post for [sessions]: one per change, none while there is no session. */
        fun follow(sessions: Flow<ScreenSession?>, names: (ScreenSession) -> List<String>): Flow<MirrorNotice> =
            sessions.filterNotNull().map { of(it, names(it)) }.distinctUntilChanged()

        /**
         * Whether the Wi-Fi high-performance lock is worth holding for [session]: not once the reconnection attempts
         * after a loss are over (nothing is encoded or sent until the user reconnects).
         */
        fun wifiHighPerf(session: ScreenSession?): Boolean = !(session?.status == SessionStatus.Lost && !session.retrying)
    }
}
