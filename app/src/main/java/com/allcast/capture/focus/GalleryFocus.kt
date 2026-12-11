package com.allcast.capture.focus

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log

/**
 * Which apps are galleries: those that are the phone's gallery (CATEGORY_APP_GALLERY) or open photos (ACTION_VIEW of
 * an image type) without being web browsers, plus the well-known galleries ([KNOWN]) in case their filters say otherwise.
 * [handlers] is asked once, the first time it is needed.
 */
class GalleryApps(
    private val ownPackage: String,
    handlers: () -> Set<String>,
) {
    private val found by lazy { runCatching(handlers).onFailure { Log.w(TAG, "gallery apps", it) }.getOrDefault(emptySet()) }

    fun isGallery(pkg: String): Boolean = pkg != ownPackage && (pkg in KNOWN || pkg in found)

    companion object {
        private const val TAG = "AllcastFocus"

        /** Galleries of the main phone makers, and the common ones. */
        val KNOWN = setOf(
            "com.sec.android.gallery3d",
            "com.google.android.apps.photos",
            "com.google.android.apps.photosgo",
            "com.miui.gallery",
            "com.oneplus.gallery",
            "com.coloros.gallery3d",
            "com.oppo.gallery3d",
            "com.vivo.gallery",
            "com.huawei.photos",
            "com.android.gallery3d",
            "com.motorola.gallery",
            "com.asus.gallery",
            "com.sonyericsson.album",
            "com.lge.gallery",
            "com.nothing.gallery",
            "com.transsion.gallery",
            "com.simplemobiletools.gallery.pro",
            "org.fossify.gallery",
            "com.alensw.PicFolder",
        )

        /** The galleries installed on the phone, as the package manager tells (the queries are in the manifest). */
        fun installed(context: Context): GalleryApps = GalleryApps(context.packageName) { handlers(context.packageManager) }

        internal fun handlers(pm: PackageManager): Set<String> {
            fun query(intent: Intent): Set<String> {
                val list = if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                else @Suppress("DEPRECATION") pm.queryIntentActivities(intent, 0)
                return list.mapNotNull { it.activityInfo?.packageName }.toSet()
            }
            val gallery = query(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY))
            val viewers = query(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/images/media/1"), "image/*"))
            val browsers = query(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/")).addCategory(Intent.CATEGORY_BROWSABLE))
            return gallery + (viewers - browsers)
        }
    }
}

/**
 * The app in front, from the usage events (ACTIVITY_RESUMED, also known as MOVE_TO_FOREGROUND): each [poll] reads the
 * events since the one before ([lookBackMs] the first time) and keeps the last app resumed.
 * [resumed] gives the package of the last resume between two times (ms since the epoch), null when there was none.
 */
class ForegroundTracker(
    private val resumed: (fromMs: Long, toMs: Long) -> String?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val lookBackMs: Long = 60 * 60_000L,
) {
    var current: String? = null
        private set

    private var since = -1L

    fun poll(): String? {
        val now = clock()
        // A little overlap: an event written late (the system flushes them in batches) is not missed.
        val from = if (since < 0) now - lookBackMs else since - OVERLAP_MS
        resumed(from, now)?.let { current = it }
        since = now
        return current
    }

    fun reset() {
        current = null
        since = -1
    }

    companion object {
        private const val OVERLAP_MS = 2_000L

        /** The last ACTIVITY_RESUMED between two times, from Android's usage events. */
        fun usageEvents(usm: UsageStatsManager): (Long, Long) -> String? = { from, to ->
            val events = usm.queryEvents(from, to)
            val e = UsageEvents.Event()
            var last: String? = null
            var lastAt = Long.MIN_VALUE
            while (events != null && events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED && e.timeStamp >= lastAt) {
                    last = e.packageName
                    lastAt = e.timeStamp
                }
            }
            last
        }
    }
}

/**
 * The gallery in front, if any, while usage access is granted ([UsageAccess]); asked every half second by the screen
 * capture while « Photos en plein écran sur la TV » is on. Used on one thread.
 */
class GalleryFocus(
    private val granted: () -> Boolean,
    private val galleries: GalleryApps,
    private val tracker: ForegroundTracker,
) {
    /** The gallery's package, or null (another app in front, no usage access). */
    fun galleryInFront(): String? {
        if (!granted()) {
            tracker.reset()
            return null
        }
        val pkg = runCatching { tracker.poll() }.onFailure { Log.w("AllcastFocus", "usage events", it) }.getOrNull()
        return pkg?.takeIf(galleries::isGallery)
    }

    companion object {
        fun of(context: Context): GalleryFocus? {
            val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
            return GalleryFocus(
                { UsageAccess.granted(context) },
                GalleryApps.installed(context),
                ForegroundTracker(ForegroundTracker.usageEvents(usm)),
            )
        }
    }
}
