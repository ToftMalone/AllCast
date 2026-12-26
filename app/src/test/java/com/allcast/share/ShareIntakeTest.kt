package com.allcast.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What another app's intent may hold: nothing of it is trusted, and nothing of it makes Allcast stop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35, 33])
class ShareIntakeTest {
    private val own = "com.allcast"
    private val a = Uri.parse("content://media/external/images/media/1")
    private val b = Uri.parse("content://com.whatsapp.provider.media/item/2")

    private fun many(vararg uris: Any?) = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        @Suppress("UNCHECKED_CAST")
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()) as ArrayList<Uri>)
    }

    private fun uris(i: Intent?) = ShareIntake.read(i, own).uris

    @Test fun oneOrSeveralInTheOrderGiven() {
        assertEquals(listOf(b), uris(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, b)))
        assertEquals(listOf(b, a), uris(many(b, a, b)))
        // One alone sent as several, and the clip only.
        assertEquals(listOf(a), uris(many(a)))
        val clip = ClipData.newRawUri("", a).apply { addItem(ClipData.Item(b)); addItem(ClipData.Item("text")) }
        assertEquals(listOf(a, b), uris(Intent(Intent.ACTION_SEND_MULTIPLE).apply { clipData = clip }))
    }

    @Test fun onlyContentThatIsNotAllcastsOwn() {
        val r = ShareIntake.read(
            many(
                a, Uri.parse("file:///data/data/com.allcast/no_backup/last_crash.txt"), Uri.parse("https://example.org/a.jpg"),
                Uri.parse("content:opaque"), Uri.parse("content:///nobody"), Uri.EMPTY,
                Uri.parse("content://com.allcast.androidx-startup/x"), Uri.parse("content://0@com.allcast.files/x"), Uri.parse("content://com.allcast/x"),
                Uri.parse("content://media/" + "x".repeat(5_000)), Uri.parse("content://com.allcaster/x"),
            ),
            own,
        )
        assertEquals(listOf(a, Uri.parse("content://com.allcaster/x")), r.uris)
        assertEquals(9, r.refused)
    }

    @Test fun aBoundedNumberAndTheRestCounted() {
        val r = ShareIntake.read(many(*Array(ShareIntake.MAX + 12) { Uri.parse("content://media/$it") }), own)
        assertEquals(ShareIntake.MAX, r.uris.size)
        assertEquals("content://media/0", r.uris.first().toString())
        assertEquals(12, r.tooMany)
        assertEquals(0, r.refused)
    }

    @Test fun malformedIntentsHoldNothing() {
        val broken = listOf(
            null, Intent(), Intent(Intent.ACTION_VIEW, a), Intent(Intent.ACTION_SEND), Intent(Intent.ACTION_SEND_MULTIPLE),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, "content://media/1"),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Bundle()),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, 3),
            Intent(Intent.ACTION_SEND_MULTIPLE).putExtra(Intent.EXTRA_STREAM, a),
            many(null, null), many(Bundle(), Intent()), many("content://media/1"),
            Intent(Intent.ACTION_SEND).apply { clipData = ClipData.newPlainText("", "hello") },
            // Extras that cannot be read at all.
            unreadable(),
        )
        broken.forEach { assertTrue("$it", uris(it).isEmpty()) }
    }

    /** What Android throws when an extra is of a class this app does not have. */
    private fun unreadable() = object : Intent(Intent.ACTION_SEND) {
        @Deprecated("") override fun <T : android.os.Parcelable> getParcelableExtra(name: String?): T? = throw BadParcelableException("$a")
        override fun <T : Any> getParcelableExtra(name: String?, clazz: Class<T>): T? = throw BadParcelableException("$a")
    }
}
