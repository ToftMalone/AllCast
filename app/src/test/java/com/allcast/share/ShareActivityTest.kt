package com.allcast.share

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.allcast.MainActivity
import com.allcast.ShareApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The door « Partager » comes through: Allcast's one screen, the right to read passed on, never a share twice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ShareApp::class)
class ShareActivityTest {
    private val app get() = ApplicationProvider.getApplicationContext<ShareApp>()
    private val uris = listOf("content://com.other/photo1", "content://com.other/photo2").map(Uri::parse)

    private fun share(flags: Int = 0) = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).setType("image/*").addFlags(flags)
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))

    private fun open(intent: Intent) = Robolectric.buildActivity(ShareActivity::class.java, intent).create().get().also { ShadowLooper.idleMainLooper() }

    @Test fun theShareSheetFindsIt() {
        for (type in listOf("image/jpeg", "video/mp4", "image/*", "*/*")) for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            val found = app.packageManager.queryIntentActivities(Intent(action).setType(type).addCategory(Intent.CATEGORY_DEFAULT), 0)
            assertTrue("$action $type", found.any { it.activityInfo.name == ShareActivity::class.java.name && it.activityInfo.packageName == app.packageName })
        }
        assertTrue(app.packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND).setType("text/plain"), 0).none { it.activityInfo.packageName == app.packageName })
        assertFalse(app.packageManager.getServiceInfo(ComponentName(app, ShareHoldService::class.java), 0).exported)
    }

    @Test fun itBringsAllcastsOneScreenAndPassesTheRightToRead() {
        val activity = open(share())
        assertTrue(activity.isFinishing)
        val main = shadowOf(activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, main.component?.className)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION
        assertEquals(flags, main.flags and flags)
        assertEquals(uris, main.clips())
        assertNull("nothing to replay", main.extras)
        // And to the service, which outlives the page.
        val hold = shadowOf(app).nextStartedService
        assertEquals(ShareHoldService::class.java.name, hold.component?.className)
        assertEquals(uris, hold.clips())
        assertTrue(hold.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(uris.map(Uri::toString), app.share.share.value!!.items.map { it.uri })
    }

    private fun Intent.clips() = clipData?.let { c -> List(c.itemCount) { c.getItemAt(it).uri } }

    /** Android refuses a whole intent for one right Allcast does not have. */
    @Test fun onlyTheRightsAllcastHasArePassedOn() {
        app.denied = setOf(uris[0])
        assertEquals(listOf(uris[1]), Intent().alsoReading(app, uris).clips())
        app.denied = uris.toSet()
        val none = Intent().alsoReading(app, uris)
        assertNull(none.clipData)
        assertEquals(0, none.flags)
    }

    @Test fun fromTheRecentAppsOrRecreatedItSharesNothing() {
        open(share(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertNull(app.share.share.value)
        val again = Robolectric.buildActivity(ShareActivity::class.java, share()).create(android.os.Bundle()).get()
        assertTrue(again.isFinishing)
        assertNull(shadowOf(again).nextStartedActivity)
        assertNull(app.share.share.value)
    }

    @Test fun anIntentThatHoldsNothingStillOpensAllcast() {
        val a = open(Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, 7))
        assertEquals(MainActivity::class.java.name, shadowOf(a).nextStartedActivity.component?.className)
        assertNull(app.share.share.value)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun theServiceKeepsItsIntentAndNotAfterTheProcess() {
        val c = Robolectric.buildService(ShareHoldService::class.java).create()
        // The rights go with the service only for an intent kept to be delivered again (ActiveServices).
        assertEquals(Service.START_REDELIVER_INTENT, c.get().onStartCommand(Intent(), 0, 1))
        assertEquals(Service.START_NOT_STICKY, c.get().onStartCommand(Intent(), Service.START_FLAG_REDELIVERY, 2))
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
    }

    @Test fun swipedAwayTheShareGoesButNotWithTheDoorsOwnTask() {
        open(share())
        val service = Robolectric.buildService(ShareHoldService::class.java).create().get()
        service.onTaskRemoved(Intent(app, ShareActivity::class.java))
        assertNotNull(app.share.share.value)
        service.onTaskRemoved(Intent(app, MainActivity::class.java))
        assertNull(app.share.share.value)
    }
}
