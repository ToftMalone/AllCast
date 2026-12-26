package com.allcast.share

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.allcast.FakeApp
import com.allcast.model.MediaType
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Another app's provider: each file does what its name says. */
class OtherApp : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = when (uri.lastPathSegment) {
        "photo", "bare", "odd" -> "image/jpeg"
        "upper" -> "IMAGE/PNG"
        "video" -> "video/mp4"
        "text" -> "text/plain"
        "denied" -> throw SecurityException("no right to $uri")
        "silent" -> { never.await(); "image/jpeg" }
        else -> null
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = when (uri.lastPathSegment) {
        "photo" -> MatrixCursor(arrayOf("_display_name", "datetaken", "date_modified")).apply { addRow(arrayOf<Any>("a.jpg", 1_700_000_000_000, 1_700_000_100)) }
        "video" -> MatrixCursor(arrayOf("duration", "last_modified")).apply { addRow(arrayOf<Any>(9_000, 1_700_000_000_000)) }
        "odd" -> MatrixCursor(arrayOf("datetaken", "date_added", "duration")).apply { addRow(arrayOf<Any>("yesterday", Long.MAX_VALUE, -4)) }
        "upper" -> throw IllegalStateException("$uri")
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object { val never = CountDownLatch(1) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class ShareReaderTest {
    @After fun letGo() = OtherApp.never.countDown()

    @Test fun whatEachFileSaysOfItself() {
        Robolectric.buildContentProvider(OtherApp::class.java).create("com.other.files")
        val names = listOf("photo", "video", "bare", "upper", "odd", "text", "denied", "unknown", "silent")
        val start = SystemClock.elapsedRealtime()
        val facts = runBlocking { AndroidShareReader(ApplicationProvider.getApplicationContext()).read(names.map { "content://com.other.files/$it" }) }
        assertEquals(ShareFacts(MediaType.Photo, 1_700_000_000_000, 0, 1_700_000_100_000), facts[0])
        assertEquals(ShareFacts(MediaType.Video, 1_700_000_000_000, 9_000, 1_700_000_000_000), facts[1])
        // Nothing said of the date, a provider that fails: still a photo.
        assertEquals(List(2) { ShareFacts(MediaType.Photo) }, facts.subList(2, 4))
        assertEquals(MediaType.Photo, facts[4]?.type)
        assertTrue("${facts[4]}", facts[4]!!.dateMs <= System.currentTimeMillis() + 86_400_000)
        assertEquals(0L, facts[4]!!.durationMs)
        // Not a photo nor a video, refused, unknown, and one that never answers.
        assertEquals(listOf(null, null, null, null), facts.subList(5, 9))
        assertTrue(SystemClock.elapsedRealtime() - start < 10_000)
    }

    @Test fun anAppThatIsNotThere() = runBlocking {
        assertEquals(listOf(null), AndroidShareReader(ApplicationProvider.getApplicationContext()).read(listOf("content://com.gone/x")))
    }
}
