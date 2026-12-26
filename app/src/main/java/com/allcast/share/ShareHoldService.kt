package com.allcast.share

import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.Process
import com.allcast.AllcastApplication
import com.allcast.MainActivity

/**
 * Keeps the right to read the shared files while Allcast's page is closed. Android ties that right to what the intent was
 * sent to: MainActivity loses it when it is swiped away, while the cast goes on and may read a photo again. A started
 * service holds it as long as it is started, and loses it with its process: nothing is left of a share.
 */
class ShareHoldService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || flags and START_FLAG_REDELIVERY != 0) {
            // The process died, and the share with it.
            stopSelf()
            return START_NOT_STICKY
        }
        // Not for the redelivery: Android gives the right back when the service stops only for the intents it keeps to
        // deliver again; for the others it would stay until the phone restarts.
        return START_REDELIVER_INTENT
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Not the task ShareActivity may have had for an instant.
        if (rootIntent?.component?.className == MainActivity::class.java.name) (application as? AllcastApplication)?.share?.leave()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        fun start(context: Context, uris: List<Uri>) {
            // Refused in the background, or a file whose right cannot be passed on: MainActivity still has it.
            runCatching { context.startService(Intent(context, ShareHoldService::class.java).alsoReading(context, uris)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ShareHoldService::class.java)) }
        }
    }
}

/**
 * This intent also carries the right to read those of [uris] that Allcast was given it for. The others need none (an open
 * provider), or cannot be read: passing them on would make Android refuse the whole intent.
 */
internal fun Intent.alsoReading(context: Context, uris: List<Uri>): Intent {
    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    val pid = Process.myPid()
    val uid = Process.myUid()
    val given = runCatching {
        val rights = context.checkUriPermissions(uris, pid, uid, read)
        uris.filterIndexed { i, _ -> rights[i] == PackageManager.PERMISSION_GRANTED }
    }.getOrDefault(emptyList())
    if (given.isEmpty()) return this
    clipData = ClipData("", arrayOf("image/*", "video/*"), ClipData.Item(given.first())).apply {
        given.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    return addFlags(read)
}
