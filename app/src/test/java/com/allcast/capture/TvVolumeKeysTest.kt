package com.allcast.capture

import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.allcast.FakeApp
import com.allcast.cast.TvVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The phone's volume keys reach the TV: Android hands a remote session's [android.media.VolumeProvider] the keys
 * through the session's callback handler (MediaSession.dispatchAdjustVolume, as the system's binder call does). A
 * session without a callback drops them silently.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class TvVolumeKeysTest {
    private val steps = ArrayList<Int>()
    private val sets = ArrayList<Int>()
    private val keys = TvVolumeKeys(ApplicationProvider.getApplicationContext(), { steps += it }, { sets += it })

    private fun session(): MediaSession =
        TvVolumeKeys::class.java.getDeclaredField("session").apply { isAccessible = true }.get(keys) as MediaSession

    /** What the system does for a key press or the panel's slider (MediaSession.CallbackStub). */
    private fun dispatch(method: String, value: Int) {
        val user = MediaSessionManager.RemoteUserInfo("com.android.systemui", 1000, 1000)
        MediaSession::class.java.getDeclaredMethod(method, MediaSessionManager.RemoteUserInfo::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(session(), user, value)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun keysAndSliderReachTheTv() {
        keys.update(TvVolume(0.5))
        assertTrue(keys.active)
        dispatch("dispatchAdjustVolume", AudioManager.ADJUST_RAISE)
        dispatch("dispatchAdjustVolume", AudioManager.ADJUST_LOWER)
        dispatch("dispatchSetVolumeTo", 7)
        assertEquals(listOf(1, -1), steps)
        assertEquals(listOf(7), sets)
        keys.update(null)
        assertFalse(keys.active)
    }
}
