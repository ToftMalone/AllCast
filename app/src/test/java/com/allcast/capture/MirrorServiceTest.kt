package com.allcast.capture

import androidx.test.core.app.ApplicationProvider
import com.allcast.MediaCastApp
import com.allcast.cast.CastController
import com.allcast.cast.CastResult
import com.allcast.data.Quality
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPowerManager

/** The mirroring service, over the real casting core with a fake phone and TV. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MediaCastApp::class)
class MirrorServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<MediaCastApp>()
    private val tv = Device(
        "tv", "TV du salon", DeviceKind.Tv,
        listOf(Endpoint(Protocol.GoogleCast, "192.168.1.20", 8009, setOf(Capability.Mirror))),
    )

    /** Swiped away while the system's dialog shows: its answer never comes, and the next opening must not ask again. */
    @Test fun swipingAllcastAwayDropsTheConsentAsked() {
        assertTrue(app.cast.startMirroring(tv, ScreenSource.WholeScreen))
        ShadowLooper.idleMainLooper()
        assertTrue(app.cast.requests.value is CastController.Request.Consent)
        val service = Robolectric.buildService(MirrorService::class.java).create()
        service.get().onTaskRemoved(null)
        ShadowLooper.idleMainLooper()
        assertNull(app.cast.requests.value)
        assertFalse(app.cast.casting)
        service.destroy()
    }

    /** The TV lost and its attempts over: nothing keeps the phone awake any more, until the user reconnects. */
    @Test fun theWakeLockIsLetGoWhileTheTvIsLostForGood() {
        val live = ScreenSession("tv", Protocol.GoogleCast, ScreenSource.Media, startedAt = 0)
        var started: CastResult<*>? = null
        CoroutineScope(Dispatchers.Main.immediate).launch {
            started = MirrorService.startMedia(app, soundOnTv = false, Quality.Auto, maxLines = 1080)
        }
        val service = Robolectric.buildService(MirrorService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
        ShadowLooper.idleMainLooper()
        assertTrue(started is CastResult.Ok)
        val first = ShadowPowerManager.getLatestWakeLock()
        assertTrue(first.isHeld)
        app.cast.seedSession(live.copy(status = SessionStatus.Lost, retry = 5), null)
        ShadowLooper.idleMainLooper()
        assertTrue(first.isHeld)
        app.cast.seedSession(live.copy(status = SessionStatus.Lost, retry = 0), null)
        ShadowLooper.idleMainLooper()
        assertFalse(first.isHeld)
        app.cast.seedSession(live.copy(status = SessionStatus.Lost, retry = 1), null)
        ShadowLooper.idleMainLooper()
        val second = ShadowPowerManager.getLatestWakeLock()
        assertNotSame(first, second)
        assertTrue(second.isHeld)
        service.destroy()
        assertFalse(second.isHeld)
    }

    /** « Tester ma TV »: its own notification, the phone kept on, and nothing left once its capture is stopped. */
    @Test fun theTvTestLeavesNothingBehind() {
        var started: CastResult<com.allcast.cast.CaptureHandle>? = null
        CoroutineScope(Dispatchers.Main.immediate).launch { started = MirrorService.startTest(app, Quality.Auto, maxLines = 1080) }
        val service = Robolectric.buildService(MirrorService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
        ShadowLooper.idleMainLooper()
        val capture = (started as CastResult.Ok).value
        assertTrue(capture.test != null && capture.media == null)
        val shown = shadowOf(service.get()).lastForegroundNotification
        assertTrue(shown.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString() == app.getString(com.allcast.R.string.tv_test_notif_title))
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        MirrorService.stop(app, capture)
        service.get().onStartCommand(shadowOf(app).nextStartedService, 0, 2)
        ShadowLooper.idleMainLooper()
        assertTrue(shadowOf(service.get()).isStoppedBySelf || shadowOf(service.get()).isForegroundStopped)
        // The capture ends on a thread of its own, which a busy machine may keep waiting.
        val limit = System.nanoTime() + 10_000_000_000L
        while (capture.ended.value == null && System.nanoTime() < limit) Thread.sleep(10)
        assertTrue(capture.ended.value != null)
        service.destroy()
        assertFalse(lock.isHeld)
    }
}
