package com.allcast.capture.focus

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Which app is in front and whether it is a gallery (« Photos en plein écran sur la TV »). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GalleryFocusTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun galleriesAreTheKnownOnesAndThoseThePhoneNames() {
        val apps = GalleryApps("com.allcast") { setOf("org.example.viewer", "com.allcast") }
        assertTrue(apps.isGallery("com.sec.android.gallery3d"))
        assertTrue(apps.isGallery("com.google.android.apps.photos"))
        assertTrue(apps.isGallery("org.example.viewer"))
        assertFalse(apps.isGallery("com.allcast"))
        assertFalse(apps.isGallery("com.android.chrome"))
        // The package manager failing leaves the known ones.
        val failing = GalleryApps("com.allcast") { error("no") }
        assertTrue(failing.isGallery("com.miui.gallery"))
        assertFalse(failing.isGallery("org.example.viewer"))
    }

    private fun resolve(pkg: String) = ResolveInfo().apply {
        activityInfo = ActivityInfo().apply { packageName = pkg; name = "$pkg.Main" }
    }

    @Test fun thePackageManagerNamesTheGalleriesButNotTheBrowsers() {
        val pm = shadowOf(context.packageManager)
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY), resolve("org.example.gallery"))
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/images/media/1"), "image/*")
        pm.addResolveInfoForIntent(view, resolve("org.example.viewer"))
        pm.addResolveInfoForIntent(view, resolve("org.example.browser"))
        pm.addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/")).addCategory(Intent.CATEGORY_BROWSABLE),
            resolve("org.example.browser"),
        )
        assertEquals(setOf("org.example.gallery", "org.example.viewer"), GalleryApps.handlers(context.packageManager))
    }

    @Test fun theAppInFrontIsTheLastResumed() {
        val events = mutableListOf<Pair<Long, String>>()
        var now = 10_000_000L
        val asked = mutableListOf<LongRange>()
        val tracker = ForegroundTracker({ from, to ->
            asked += from..to
            events.filter { it.first in from..to }.maxByOrNull { it.first }?.second
        }, { now })
        events += 9_000_000L to "com.allcast"
        assertEquals("com.allcast", tracker.poll())
        // The first look goes an hour back; the next ones from the last, with 2 s of overlap.
        assertEquals(now - 3_600_000L, asked[0].first)
        now += 500
        events += now - 100 to "com.sec.android.gallery3d"
        assertEquals("com.sec.android.gallery3d", tracker.poll())
        assertEquals(10_000_000L - 2_000, asked[1].first)
        // No event since: still in front.
        now += 500
        assertEquals("com.sec.android.gallery3d", tracker.poll())
        tracker.reset()
        assertNull(tracker.current)
    }

    @Test fun usageEventsGiveTheLastActivityResumed() {
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val shadow = shadowOf(usm)
        shadow.addEvent("com.google.android.apps.photos", 1_000L, UsageEvents.Event.ACTIVITY_RESUMED)
        shadow.addEvent("com.google.android.apps.photos", 2_000L, UsageEvents.Event.ACTIVITY_PAUSED)
        shadow.addEvent("com.android.launcher", 2_100L, UsageEvents.Event.ACTIVITY_RESUMED)
        val resumed = ForegroundTracker.usageEvents(usm)
        assertEquals("com.android.launcher", resumed(0, 3_000))
        assertEquals("com.google.android.apps.photos", resumed(0, 1_500))
        assertNull(resumed(2_500, 3_000))
    }

    @Test fun aGalleryInFrontOnlyWithUsageAccess() {
        var granted = false
        var front = "com.sec.android.gallery3d"
        val focus = GalleryFocus({ granted }, GalleryApps("com.allcast") { emptySet() }, ForegroundTracker({ _, _ -> front }))
        assertNull(focus.galleryInFront())
        granted = true
        assertEquals("com.sec.android.gallery3d", focus.galleryInFront())
        front = "com.allcast"
        assertNull(focus.galleryInFront())
    }
}
