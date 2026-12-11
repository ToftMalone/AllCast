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
import com.allcast.ui.device.shortName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The « Allcast » Quick Settings tile (design/spec/04 §5.3): active with the TV's name while a cast runs (a tap stops
 * it), inactive otherwise (a tap opens Allcast on its home screen). Allcast remembers no TV, so there is no « last TV »
 * to resume. A long press opens Allcast (QS_TILE_PREFERENCES on MainActivity).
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
            combine(app.cast.session, app.cast.player) { session, player -> session?.deviceId ?: player?.deviceId }
                .collect { render(it) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    private fun deviceName(id: String): String? =
        app.cast.browserDevice?.takeIf { it.id == id }?.name
            ?: app.discovery.snapshot.value.devices.firstOrNull { it.id == id }?.name

    private fun render(deviceId: String?) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.settings_tile_label)
        if (deviceId != null) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = deviceName(deviceId)?.let(::shortName)
            tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_cast_connected)
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = null
            tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_cast)
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val cast = app.cast
        when {
            cast.session.value != null -> cast.stopSession()
            cast.player.value != null -> cast.stopPlayback()
            else -> unlockAndRun { openApp() }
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
            startActivityAndCollapse(intent)
        }
    }
}
