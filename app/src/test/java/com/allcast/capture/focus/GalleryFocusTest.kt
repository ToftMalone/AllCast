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
import org.robolectric.shadows.ShadowUsageStatsManager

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

    private fun ev(pkg: String, type: AppEvent.Type, at: Long, cls: String = "$pkg.Main", instance: Int = 0) =
        AppEvent(pkg, cls, type, at, instance)

    /** A tracker over [events] (filtered by time as Android's query is), at [now]'s time. */
    private class World(val now: LongArray = longArrayOf(10_000_000L)) {
        val events = mutableListOf<AppEvent>()
        val asked = mutableListOf<LongRange>()
        val tracker = ForegroundTracker({ from, to ->
            asked += from..to
            events.filter { it.timeMs in from..to }.sortedBy { it.timeMs }
        }, { now[0] })
        fun at(t: Long) { now[0] = t }
    }

    @Test fun theAppInFrontIsTheLastResumed() {
        val w = World()
        w.events += ev("com.allcast", AppEvent.Type.Resumed, 9_000_000L)
        assertEquals("com.allcast", w.tracker.poll().current)
        // The first look goes an hour back; the next ones from the last, with 2 s of overlap.
        assertEquals(10_000_000L - 3_600_000L, w.asked[0].first)
        w.at(10_000_500L)
        w.events += ev("com.allcast", AppEvent.Type.Paused, 10_000_390L)
        w.events += ev("com.sec.android.gallery3d", AppEvent.Type.Resumed, 10_000_400L)
        w.events += ev("com.allcast", AppEvent.Type.Stopped, 10_000_450L)
        val f = w.tracker.poll()
        assertEquals("com.sec.android.gallery3d", f.current)
        assertEquals(setOf("com.sec.android.gallery3d"), f.visible)
        assertEquals(10_000_000L - 2_000, w.asked[1].first)
        // No event since: still in front.
        w.at(10_001_000L)
        assertEquals("com.sec.android.gallery3d", w.tracker.poll().current)
        w.tracker.reset()
        assertNull(w.tracker.current)
    }

    @Test fun betweenTwoAppsBothAreInSightUntilTheFirstStops() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.tracker.poll()
        w.at(10_000_100L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_050L)
        w.events += ev("b", AppEvent.Type.Resumed, 10_000_080L)
        assertEquals(Focus("b", setOf("a", "b")), w.tracker.poll())
        w.at(10_000_200L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_150L)
        assertEquals(Focus("b", setOf("b")), w.tracker.poll())
    }

    @Test fun splitScreenAndPictureInPictureStayInSight() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.tracker.poll()
        // Split screen: the other half resumes, the first is only paused.
        w.at(10_000_100L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_010L)
        w.events += ev("b", AppEvent.Type.Resumed, 10_000_020L)
        assertEquals(setOf("a", "b"), w.tracker.poll().visible)
        // Picture-in-picture: paused, never stopped, while another app is in front.
        w.at(10_060_000L)
        w.events += ev("b", AppEvent.Type.Paused, 10_050_000L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_050_010L)
        w.events += ev("c", AppEvent.Type.Resumed, 10_050_020L)
        assertEquals(Focus("c", setOf("b", "c")), w.tracker.poll())
    }

    @Test fun aPackageIsInSightWhileAnyOfItsActivitiesIs() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L, "a.List")
        w.tracker.poll()
        w.at(10_000_100L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_010L, "a.List")
        w.events += ev("a", AppEvent.Type.Resumed, 10_000_020L, "a.Detail")
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_030L, "a.List")
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        w.at(10_000_200L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_110L, "a.Detail")
        w.events += ev("b", AppEvent.Type.Resumed, 10_000_120L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_130L, "a.Detail")
        assertEquals(Focus("b", setOf("b")), w.tracker.poll())
    }

    @Test fun theLateStopOfTheInstanceBeforeLeavesTheOneInFrontInSight() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.tracker.poll()
        // A second screen of the same activity class: the first one stops once the second is resumed.
        w.at(10_000_100L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_010L)
        w.events += ev("a", AppEvent.Type.Resumed, 10_000_020L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        w.at(10_000_700L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_600L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        assertEquals(10_000_020L, w.tracker.visibleSince("a"))
        // The same events read again (2 s of overlap).
        w.at(10_000_800L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        // Back to the first one: the second one's STOPPED is as late.
        w.at(10_001_000L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_910L)
        w.events += ev("a", AppEvent.Type.Resumed, 10_000_920L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_950L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        // Then the app leaves: its own PAUSED and STOPPED.
        w.at(10_001_200L)
        w.events += ev("a", AppEvent.Type.Paused, 10_001_110L)
        w.events += ev("b", AppEvent.Type.Resumed, 10_001_120L)
        assertEquals(Focus("b", setOf("a", "b")), w.tracker.poll())
        w.at(10_001_300L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_001_210L)
        assertEquals(Focus("b", setOf("b")), w.tracker.poll())
        w.at(10_001_400L)
        assertEquals(Focus("b", setOf("b")), w.tracker.poll())
    }

    @Test fun theFirstLookSeesTheSecondInstanceToo() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_990_000L)
        w.events += ev("a", AppEvent.Type.Paused, 9_995_000L)
        w.events += ev("a", AppEvent.Type.Resumed, 9_995_010L)
        w.events += ev("a", AppEvent.Type.Stopped, 9_995_500L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
    }

    /** A look at the recent apps, then much later the app dies in front: a STOPPED alone, which must count. */
    @Test fun anAppThatDiesInFrontLeavesTheScreen() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.events += ev("a", AppEvent.Type.Paused, 9_999_500L)
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_900L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        w.at(10_060_000L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_059_000L)
        w.events += ev("home", AppEvent.Type.Resumed, 10_059_100L)
        assertEquals(Focus("home", setOf("home")), w.tracker.poll())
    }

    /** Only one STOPPED is owed for each screen covered. */
    @Test fun aSecondLateStopCounts() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.events += ev("a", AppEvent.Type.Paused, 9_999_100L)
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_110L)
        w.events += ev("a", AppEvent.Type.Stopped, 9_999_700L)
        assertEquals(Focus("a", setOf("a")), w.tracker.poll())
        w.at(10_001_000L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_900L)
        assertEquals(emptySet<String>(), w.tracker.poll().visible)
    }

    /** Where Android names the instances: also under another app's dialog, which pauses the second screen. */
    @Test fun namedInstancesAreToldApart() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L, instance = 1)
        w.events += ev("a", AppEvent.Type.Paused, 9_999_100L, instance = 1)
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_110L, instance = 2)
        w.events += ev("a", AppEvent.Type.Paused, 9_999_200L, instance = 2)
        w.events += ev("dialog", AppEvent.Type.Resumed, 9_999_210L, instance = 3)
        w.events += ev("a", AppEvent.Type.Stopped, 9_999_700L, instance = 1)
        assertEquals(Focus("dialog", setOf("a", "dialog")), w.tracker.poll())
        w.at(10_001_000L)
        w.events += ev("dialog", AppEvent.Type.Stopped, 10_000_500L, instance = 3)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_600L, instance = 2)
        assertEquals(emptySet<String>(), w.tracker.poll().visible)
    }

    @Test fun aStopWithoutAPauseTakesTheActivityOutOfSight() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.tracker.poll()
        // Up to Android 15, an activity that stops at once reports no PAUSED.
        w.at(10_000_100L)
        w.events += ev("b", AppEvent.Type.Resumed, 10_000_010L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_020L)
        assertEquals(Focus("b", setOf("b")), w.tracker.poll())
        // Seen again after its stop: a new start, not a second instance.
        w.at(10_000_300L)
        w.events += ev("a", AppEvent.Type.Resumed, 10_000_210L)
        w.events += ev("b", AppEvent.Type.Resumed, 10_000_220L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_230L)
        assertEquals(Focus("b", setOf("b")), w.tracker.poll())
    }

    @Test fun readingTheOverlapAgainChangesNothing() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.tracker.poll()
        w.at(10_000_100L)
        w.events += ev("a", AppEvent.Type.Paused, 10_000_010L)
        w.events += ev("b", AppEvent.Type.Resumed, 10_000_020L)
        w.events += ev("a", AppEvent.Type.Stopped, 10_000_030L)
        val once = w.tracker.poll()
        // The next polls read the same events again (2 s of overlap): the same answer.
        w.at(10_000_200L)
        assertEquals(once, w.tracker.poll())
        w.at(10_000_300L)
        assertEquals(once, w.tracker.poll())
        // An older event written late does not undo a newer one.
        w.events += ev("a", AppEvent.Type.Resumed, 10_000_005L)
        w.at(10_000_400L)
        assertEquals(once, w.tracker.poll())
    }

    @Test fun theFirstLookKeepsTheLastResumedAndTheRecentlyPaused() {
        val w = World()
        // An hour of history: an activity never reported stopped, one paused long ago, one paused just now.
        w.events += ev("stale", AppEvent.Type.Resumed, 7_000_000L)
        w.events += ev("old", AppEvent.Type.Resumed, 8_000_000L)
        w.events += ev("old", AppEvent.Type.Paused, 8_000_100L)
        w.events += ev("pip", AppEvent.Type.Resumed, 9_990_000L)
        w.events += ev("pip", AppEvent.Type.Paused, 9_995_000L)
        w.events += ev("front", AppEvent.Type.Resumed, 9_995_100L)
        assertEquals(Focus("front", setOf("front", "pip")), w.tracker.poll())
    }

    @Test fun visibleSinceGivesWhenTheAppCameInSight() {
        val w = World()
        w.events += ev("a", AppEvent.Type.Resumed, 9_999_000L)
        w.tracker.poll()
        assertEquals(9_999_000L, w.tracker.visibleSince("a"))
        assertNull(w.tracker.visibleSince("b"))
    }

    @Test fun usageEventsReadResumedPausedAndStopped() {
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val shadow = shadowOf(usm)
        fun add(pkg: String, cls: String, at: Long, type: Int) = shadow.addEvent(
            ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass(cls).setTimeStamp(at).setEventType(type).build(),
        )
        add("com.google.android.apps.photos", "Photos", 1_000L, UsageEvents.Event.ACTIVITY_RESUMED)
        add("com.google.android.apps.photos", "Photos", 2_000L, UsageEvents.Event.ACTIVITY_PAUSED)
        add("com.android.launcher", "Home", 2_100L, UsageEvents.Event.ACTIVITY_RESUMED)
        add("com.google.android.apps.photos", "Photos", 2_200L, UsageEvents.Event.ACTIVITY_STOPPED)
        add("com.android.launcher", "Home", 2_300L, UsageEvents.Event.SCREEN_INTERACTIVE)
        val read = ForegroundTracker.usageEvents(usm)
        assertEquals(
            listOf(
                AppEvent("com.google.android.apps.photos", "Photos", AppEvent.Type.Resumed, 1_000L),
                AppEvent("com.google.android.apps.photos", "Photos", AppEvent.Type.Paused, 2_000L),
                AppEvent("com.android.launcher", "Home", AppEvent.Type.Resumed, 2_100L),
                AppEvent("com.google.android.apps.photos", "Photos", AppEvent.Type.Stopped, 2_200L),
            ),
            read(0, 3_000),
        )
        assertTrue(read(2_500, 3_000).isEmpty())
    }

    @Test fun aGalleryInFrontOnlyWithUsageAccess() {
        var granted = false
        var front = "com.sec.android.gallery3d"
        val focus = GalleryFocus(
            { granted }, GalleryApps("com.allcast") { emptySet() },
            ForegroundTracker({ _, _ -> listOf(AppEvent(front, "$front.Main", AppEvent.Type.Resumed, 1L)) }),
        )
        assertNull(focus.galleryIn(focus.poll()?.current))
        granted = true
        assertEquals("com.sec.android.gallery3d", focus.galleryIn(focus.poll()?.current))
        assertEquals("com.sec.android.gallery3d", focus.galleryIn(focus.poll()?.current))
        assertNull(focus.galleryIn("com.allcast"))
        assertNull(focus.galleryIn(null))
    }
}
