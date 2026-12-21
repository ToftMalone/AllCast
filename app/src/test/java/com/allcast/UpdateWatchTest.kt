package com.allcast

import android.app.NotificationManager
import android.app.job.JobScheduler
import androidx.test.core.app.ApplicationProvider
import com.allcast.session.CastNotifications
import com.allcast.update.UpdateInfo
import com.allcast.update.UpdateWatch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The search for a newer release while the app is closed (update/UpdateWatch.kt). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class, qualifiers = "fr")
class UpdateWatchTest {
    private val app = ApplicationProvider.getApplicationContext<FakeApp>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val shown get() = shadowOf(nm).allNotifications

    private fun release(v: String) = UpdateInfo(v, "v$v", "", "https://github.com/", 1, null)
    private fun search(busy: Boolean = false) = runBlocking { UpdateWatch.run(app, busy) }

    @Test fun plannedEveryFiveHoursFromTheFirstStart() {
        val jobs = app.getSystemService(JobScheduler::class.java)
        val job = jobs.allPendingJobs.single { it.id == UpdateWatch.JOB_ID }
        assertEquals(5 * 3_600_000L, job.intervalMillis)
        assertTrue(job.isPersisted)
        UpdateWatch.schedule(app)
        assertEquals(1, jobs.allPendingJobs.size)
    }

    @Test fun aNewerVersionIsNotifiedOnce() {
        search()
        assertEquals(0, shown.size)
        app.newer = { release("9.1") }
        search()
        val n = shown.single()
        assertEquals("Allcast 9.1 est disponible", n.extras.getString("android.title"))
        val tap = shadowOf(n.contentIntent).savedIntent
        assertEquals(CastNotifications.OPEN_UPDATE, tap.getStringExtra(CastNotifications.EXTRA_OPEN))
        // Swept away: not told again, until the next version.
        nm.cancelAll()
        search()
        assertEquals(0, shown.size)
        app.newer = { release("9.2") }
        search()
        assertEquals(1, shown.size)
    }

    @Test fun quietWhileInUseOfflineOrTurnedOff() {
        app.newer = { release("9.1") }
        search(busy = true)
        app.newer = { throw java.io.IOException("offline") }
        search()
        app.newer = { release("9.1") }
        shadowOf(nm).setNotificationsEnabled(false)
        search()
        assertEquals(0, shown.size)
        // Turned on again: told then.
        shadowOf(nm).setNotificationsEnabled(true)
        search()
        assertEquals(1, shown.size)
    }
}
