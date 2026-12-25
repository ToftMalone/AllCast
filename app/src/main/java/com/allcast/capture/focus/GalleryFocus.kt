package com.allcast.capture.focus

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.net.toUri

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
            val viewers = query(Intent(Intent.ACTION_VIEW).setDataAndType("content://media/external/images/media/1".toUri(), "image/*"))
            val browsers = query(Intent(Intent.ACTION_VIEW, "https://example.com/".toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
            return gallery + (viewers - browsers)
        }
    }
}

/**
 * One of Android's usage events about an activity: resumed, paused (still visible) or stopped (out of sight).
 * [instance]: which one of its class, 0 when Android does not say ([ForegroundTracker.usageEvents]).
 */
data class AppEvent(val pkg: String, val cls: String, val type: Type, val timeMs: Long, val instance: Int = 0) {
    enum class Type { Resumed, Paused, Stopped }
}

/** The app in front ([current], the last resumed) and every app with an activity in sight ([visible]). */
data class Focus(val current: String?, val visible: Set<String>)

/**
 * The apps in sight, from the usage events: ACTIVITY_RESUMED and ACTIVITY_PAUSED keep an activity visible (a paused
 * activity is still drawn: split screen, picture-in-picture, the moment between two apps), ACTIVITY_STOPPED removes
 * it. Activities are told apart by (package, class, instance); a package is visible while any of its activities is.
 * On a phone that does not name the instances, when an app opens a second screen of the same class (or comes back from
 * it), the STOPPED of the one covered comes after the RESUMED of the one in front, and is left out ([Last.covered]).
 * Each [poll] reads the events since the one before (with a little overlap: those already read are skipped); an event
 * applies only when it is not older than the last one applied to its activity. The first poll looks [lookBackMs] back
 * and keeps only the last resumed activity and the activities paused in the last [FIRST_PAUSED_MS] (an activity whose
 * STOPPED was never written would otherwise stay in sight for ever).
 * [events] gives the events between two times (ms since the epoch), in order.
 */
class ForegroundTracker(
    private val events: (fromMs: Long, toMs: Long) -> List<AppEvent>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val lookBackMs: Long = 60 * 60_000L,
) {
    /** The package of the last activity resumed. */
    var current: String? = null
        private set

    /** When the event that made [current] came (ms since the epoch). */
    var currentAt: Long = Long.MIN_VALUE
        private set

    private data class Key(val pkg: String, val cls: String, val instance: Int)

    /**
     * [covered]: how many times it was resumed after a pause without a stop in between, the last time at [coveredAt]:
     * each may be another instance of the class (never counted when Android names them), whose predecessor's STOPPED is
     * still to come, within [LATE_STOP_MS].
     */
    private class Last(val type: AppEvent.Type, val timeMs: Long, val covered: Int, val coveredAt: Long)

    /** Each activity's last event applied. */
    private val last = HashMap<Key, Last>()
    private var lastResumed: Key? = null
    private var since = -1L
    /** What the last poll read: the next one reads its end again. */
    private var read = HashSet<AppEvent>()

    /** The time of the newest event that made [pkg] visible (resumed or paused), or null when it is not visible. */
    fun visibleSince(pkg: String): Long? =
        last.entries.filter { it.key.pkg == pkg && it.value.type != AppEvent.Type.Stopped }.maxOfOrNull { it.value.timeMs }

    fun poll(): Focus {
        val now = clock()
        val first = since < 0
        // A little overlap: an event written late (the system flushes them in batches) is not missed.
        val from = if (first) now - lookBackMs else since - OVERLAP_MS
        val new = events(from, now)
        for (e in new) if (e !in read) apply(e)
        read = HashSet(new)
        if (first) {
            last.entries.removeAll { (k, v) ->
                v.type != AppEvent.Type.Stopped && k != lastResumed && !(v.type == AppEvent.Type.Paused && v.timeMs >= now - FIRST_PAUSED_MS)
            }
        }
        since = now
        return focus()
    }

    private fun apply(e: AppEvent) {
        val key = Key(e.pkg, e.cls, e.instance)
        val was = last[key]
        if (was != null && e.timeMs < was.timeMs) return
        if (e.type == AppEvent.Type.Stopped && was != null && was.type == AppEvent.Type.Resumed &&
            was.covered > 0 && e.timeMs - was.coveredAt <= LATE_STOP_MS
        ) {
            // The late STOPPED of the instance before: the one resumed since is in front. Once for each, and not for
            // ever: an app that dies in front says STOPPED alone, and must not stay in sight.
            last[key] = Last(was.type, was.timeMs, was.covered - 1, was.coveredAt)
            return
        }
        val again = e.instance == 0 && e.type == AppEvent.Type.Resumed && was?.type == AppEvent.Type.Paused
        last[key] = when {
            e.type == AppEvent.Type.Stopped || was == null -> Last(e.type, e.timeMs, 0, 0)
            again -> Last(e.type, e.timeMs, was.covered + 1, e.timeMs)
            else -> Last(e.type, e.timeMs, was.covered, was.coveredAt)
        }
        if (e.type == AppEvent.Type.Resumed && e.timeMs >= currentAt) {
            current = e.pkg
            currentAt = e.timeMs
            lastResumed = key
        }
    }

    private fun focus(): Focus =
        Focus(current, last.entries.filter { it.value.type != AppEvent.Type.Stopped }.mapTo(HashSet()) { it.key.pkg })

    fun reset() {
        current = null
        currentAt = Long.MIN_VALUE
        lastResumed = null
        last.clear()
        read.clear()
        since = -1
    }

    companion object {
        private const val OVERLAP_MS = 2_000L
        /** The first poll keeps the activities paused this recently (the others' STOPPED may never have come). */
        const val FIRST_PAUSED_MS = 10_000L
        /** The STOPPED of an activity that another one covers comes this long after at most (Android waits 10 s for idle). */
        const val LATE_STOP_MS = 15_000L

        /**
         * The event's instance: a system API, not in the public SDK, that apps may read; 0 where a phone's build refuses
         * it. It only tells the instances of one class apart.
         */
        private val instanceOf: (UsageEvents.Event) -> Int = runCatching {
            val get = UsageEvents.Event::class.java.getMethod("getInstanceId");
            { e: UsageEvents.Event -> runCatching { get.invoke(e) as Int }.getOrDefault(0) }
        }.getOrDefault { 0 }

        /** The activities' resumed, paused and stopped events between two times, from Android's usage events. */
        fun usageEvents(usm: UsageStatsManager): (Long, Long) -> List<AppEvent> = { from, to ->
            val events = usm.queryEvents(from, to)
            val e = UsageEvents.Event()
            val out = ArrayList<AppEvent>()
            while (events != null && events.hasNextEvent()) {
                events.getNextEvent(e)
                val type = when (e.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> AppEvent.Type.Resumed
                    UsageEvents.Event.ACTIVITY_PAUSED -> AppEvent.Type.Paused
                    UsageEvents.Event.ACTIVITY_STOPPED -> AppEvent.Type.Stopped
                    else -> null
                } ?: continue
                out += AppEvent(e.packageName, e.className.orEmpty(), type, e.timeStamp, instanceOf(e))
            }
            out
        }
    }
}

/**
 * The app in front and the apps in sight, while usage access is granted ([UsageAccess]), and whether the one in front
 * is a gallery; asked by the screen capture while « Photos en plein écran sur la TV » is on or private apps are
 * watched. Used on one thread.
 */
class GalleryFocus(
    private val granted: () -> Boolean,
    private val galleries: GalleryApps,
    val tracker: ForegroundTracker,
) {
    /** Whether usage access is granted now. */
    fun granted(): Boolean = granted.invoke()

    /** The apps in front and in sight, or null without usage access (or when the events cannot be read). */
    fun poll(): Focus? {
        if (!granted()) {
            tracker.reset()
            return null
        }
        return runCatching { tracker.poll() }.onFailure { Log.w("AllcastFocus", "usage events", it) }.getOrNull()
    }

    /** [current] when it is a gallery, else null. */
    fun galleryIn(current: String?): String? = current?.takeIf(galleries::isGallery)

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
