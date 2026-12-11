package com.allcast.capture.focus

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.Settings
import androidx.annotation.VisibleForTesting

/**
 * « Accès aux données d’utilisation » (PACKAGE_USAGE_STATS): granted by the user in Android's settings, never by a
 * dialog. Allcast reads with it only which app is in front during a mirroring, to tell a gallery (the
 * « Photos en plein écran sur la TV » setting); nothing is kept.
 */
object UsageAccess {
    /** Test seam: the screenshot tests set the answer. No screen sets it. */
    @VisibleForTesting
    @Volatile
    var override: Boolean? = null

    fun granted(context: Context): Boolean {
        override?.let { return it }
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = runCatching {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }.getOrDefault(AppOpsManager.MODE_ERRORED)
        return if (mode == AppOpsManager.MODE_DEFAULT) {
            context.checkCallingOrSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        } else mode == AppOpsManager.MODE_ALLOWED
    }

    /** Opens Android's usage access settings (on Allcast's own line where the system offers it). */
    fun openSettings(context: Context) {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK
        val own = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", context.packageName, null)).addFlags(flags)
        val list = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(flags)
        runCatching { context.startActivity(own) }.recoverCatching { context.startActivity(list) }
    }
}
