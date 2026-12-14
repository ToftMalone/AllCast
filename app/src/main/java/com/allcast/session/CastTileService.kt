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
 * - the TV lost: active, « Connexion perdue »; a tap reconnects;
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
                TileView(TileMode.of(c, s), s?.tvs?.map { it.deviceId } ?: listOfNotNull(c?.deviceId), paused, paused && s?.pauseReason == PauseReason.Private)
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

    private data class TileView(val mode: TileMode, val ids: List<String>, val paused: Boolean = false, val privateApp: Boolean = false)

    private fun deviceName(id: String): String? =
        app.cast.castDevice(id)?.name ?: app.discovery.snapshot.value.devices.firstOrNull { it.id == id }?.name

    private fun render(view: TileView) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.settings_tile_label)
        tile.state = if (view.mode == TileMode.Idle) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        val names = view.ids.mapNotNull(::deviceName)
        tile.subtitle = tileSubtitle(this, view.mode, tileNames(this, names), view.paused, view.privateApp)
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
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(CastNotifications.EXTRA_OPEN, CastNotifications.OPEN_HOME)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            // Lint flags the Intent form whatever the version: before Android 14 it is the only one there is.
            @Suppress("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}

/** The TVs' short names for the tile: one, or two joined (« TV du salon + Cuisine »); null when none is known. */
internal fun tileNames(context: Context, names: List<String>): String? = when {
    names.isEmpty() -> null
    names.size == 1 -> shortName(names[0])
    else -> context.getString(R.string.cast_names_two, shortName(names[0]), shortName(names[1]))
}

/**
 * The tile's subtitle: the TVs' [name] while casting (both of them, joined), « Paused · <TV> » while paused, « Private app hidden » while a
 * private app is in front ([privateApp]; the tile shows on the lock screen and never names the app).
 */
internal fun tileSubtitle(context: Context, mode: TileMode, name: String?, paused: Boolean, privateApp: Boolean): String? = when (mode) {
    TileMode.Idle -> null
    TileMode.Connecting -> context.getString(R.string.cast_notif_connecting)
    TileMode.Casting -> when {
        !paused -> name
        privateApp -> context.getString(R.string.cast_tile_private)
        name != null -> context.getString(R.string.cast_tile_paused_on, name)
        else -> context.getString(R.string.cast_tile_paused)
    }
    TileMode.Lost -> context.getString(R.string.cast_tile_lost)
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
