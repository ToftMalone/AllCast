package com.allcast.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.telecom.TelecomManager
import androidx.annotation.VisibleForTesting
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.allcast.capture.focus.GalleryApps
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An app the user can mark private (Settings › « Private apps »). */
data class AppEntry(
    val pkg: String,
    val label: String,
    val icon: ImageBitmap,
    /** Messages, the dialer, galleries, social and photo apps: offered first. */
    val suggested: Boolean,
)

/**
 * The phone's launchable apps (ACTION_MAIN / CATEGORY_LAUNCHER, declared in the manifest's queries: no
 * QUERY_ALL_PACKAGES), Allcast left out, sorted by name in the phone's language. Read when the page asks; nothing kept.
 */
object InstalledApps {
    /** Test seam: the screenshot tests give the list. No screen sets it. */
    @VisibleForTesting
    @Volatile
    var override: List<AppEntry>? = null

    /** Test seam: the list never comes (the page's loading state). No screen sets it. */
    @VisibleForTesting
    @Volatile
    var neverLoads = false

    suspend fun launchable(context: Context): List<AppEntry> {
        if (neverLoads) kotlinx.coroutines.awaitCancellation()
        override?.let { return it }
        return withContext(Dispatchers.Default) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val found = if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.queryIntentActivities(intent, 0)
            val suggested = suggestedPackages(context)
            val galleries = GalleryApps.installed(context)
            val collator = Collator.getInstance(Locale.getDefault())
            found.mapNotNull { it.activityInfo }
                .distinctBy { it.packageName }
                .filter { it.packageName != context.packageName }
                .mapNotNull { info ->
                    runCatching {
                        val app = info.applicationInfo
                        val category = app.category
                        AppEntry(
                            pkg = info.packageName,
                            label = app.loadLabel(pm).toString(),
                            icon = app.loadIcon(pm).toBitmap(ICON_PX, ICON_PX).asImageBitmap(),
                            suggested = info.packageName in suggested || galleries.isGallery(info.packageName) ||
                                category == ApplicationInfo.CATEGORY_SOCIAL || category == ApplicationInfo.CATEGORY_IMAGE,
                        )
                    }.getOrNull()
                }
                .sortedWith { a, b -> collator.compare(a.label, b.label) }
        }
    }

    /** How many of [packages] are still installed (a removed app stays in the setting, unseen and harmless). */
    fun installedCount(context: Context, packages: Set<String>): Int {
        override?.let { list -> return list.count { it.pkg in packages } }
        val pm = context.packageManager
        return packages.count { pkg -> runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess }
    }

    /** The phone's messages and dialer apps. */
    private fun suggestedPackages(context: Context): Set<String> = buildSet {
        runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()?.let(::add)
        runCatching { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()?.let(::add)
    }

    private const val ICON_PX = 96
}
