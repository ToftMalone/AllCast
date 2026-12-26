package com.allcast.session

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.allcast.AllcastApplication
import com.allcast.MainActivity
import com.allcast.R
import android.content.Context
import com.allcast.model.ConnectState
import com.allcast.model.PauseReason
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.ui.device.shortName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The « Allcast » Quick Settings tile (design/spec/04 §5.3), after [TileMode]:
 * - connecting: active, « Connexion… »; a tap cancels;
 * - live: active with the TV's name; paused: « En pause · <TV> »; a tap stops the cast;
 * - the TV lost: active, « Connexion perdue » (« En attente du Wi-Fi » while the cast waits for it); a tap reconnects;
 * - otherwise inactive; a tap opens Allcast on its home screen.
 * Allcast remembers no TV, so there is no « last TV » to resume. A long press opens Allcast (QS_TILE_PREFERENCES on
 * MainActivity).
 */
class CastTileService : TileService() {
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private val app get() = application as AllcastApplication

    override fun onStartListening() {
        super.onStartListening()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        job = s.launch {
            combine(app.cast.connect, app.cast.session) { c, s ->
                val paused = s?.status == SessionStatus.Paused
                TileView(
                    TileMode.of(c, s), s?.deviceId ?: c?.deviceId, paused, paused && s.pauseReason == PauseReason.Private,
                    retrying = s?.status == SessionStatus.Lost && s.retry > 0,
                    awaitsWifi = s?.status == SessionStatus.Lost && s.awaitsWifi,
                )
            }
                .distinctUntilChanged()
                .collect { render(it) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    private data class TileView(
        val mode: TileMode,
        val deviceId: String?,
        val paused: Boolean = false,
        val privateApp: Boolean = false,
        val retrying: Boolean = false,
        val awaitsWifi: Boolean = false,
    )

    private fun deviceName(id: String): String? =
        app.cast.castDevice(id)?.name ?: app.discovery.snapshot.value.devices.firstOrNull { it.id == id }?.name

    private fun render(view: TileView) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.app_title)
        tile.state = if (view.mode == TileMode.Idle) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.subtitle = tileSubtitle(this, view.mode, view.deviceId?.let(::deviceName)?.let(::shortName), view.paused, view.privateApp, view.retrying, view.awaitsWifi)
        tile.icon = Icon.createWithResource(this, if (view.mode == TileMode.Casting) R.drawable.ic_tile_cast_connected else R.drawable.ic_stat_cast)
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val cast = app.cast
        when (TileMode.of(cast.connect.value, cast.session.value)) {
            TileMode.Connecting -> cast.cancelConnect()
            TileMode.Casting -> cast.stopSession()
            TileMode.Lost -> cast.reconnect()
            TileMode.Idle -> unlockAndRun { openApp() }
        }
    }

    @Suppress("DEPRECATION")
    private fun openApp() {
        val intent = CastNotifications.withPage(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            CastNotifications.OPEN_HOME,
        )
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            // Lint flags the Intent form whatever the version: before Android 14 it is the only one there is.
            @Suppress("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}

/**
 * The tile's subtitle: the TV's [name] while casting, « Paused · <TV> » while paused, « Private app hidden » while a
 * private app is in front ([privateApp]; the tile shows on the lock screen and never names the app); « Reconnecting… »
 * while Allcast tries again on its own after a loss ([retrying]), « Waiting for Wi-Fi » while it waits for the phone's
 * Wi-Fi to do so ([awaitsWifi]), as the notification and the session page say.
 */
internal fun tileSubtitle(
    context: Context,
    mode: TileMode,
    name: String?,
    paused: Boolean,
    privateApp: Boolean,
    retrying: Boolean = false,
    awaitsWifi: Boolean = false,
): String? = when (mode) {
    TileMode.Idle -> null
    TileMode.Connecting -> context.getString(R.string.cast_notif_connecting)
    TileMode.Casting -> when {
        !paused -> name
        privateApp -> context.getString(R.string.cast_private_hidden)
        name != null -> context.getString(R.string.cast_tile_paused_on, name)
        else -> context.getString(R.string.cast_tile_paused)
    }
    TileMode.Lost -> context.getString(
        when {
            retrying -> R.string.cast_notif_title_reconnecting
            awaitsWifi -> R.string.cast_tile_lost_wifi
            else -> R.string.cast_tile_lost
        },
    )
}

/** What the tile shows and what a tap does, from the core's connection and session. */
enum class TileMode {
    Idle, Connecting, Casting, Lost;

    companion object {
        fun of(connect: ConnectState?, session: ScreenSession?): TileMode = when {
            session?.status == SessionStatus.Lost -> Lost
            session != null -> Casting
            connect != null -> Connecting
            else -> Idle
        }
    }
}
