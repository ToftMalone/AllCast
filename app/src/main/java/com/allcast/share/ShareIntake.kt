package com.allcast.share

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/**
 * What another app's « Partager » holds, before any file is looked at: its content:// URIs. The entry is open to every
 * app: nothing here trusts the intent, throws, or asks anything of another app.
 */
class ShareIntake(
    val uris: List<Uri>,
    /** Left out: not a content:// URI, or Allcast's own. */
    val refused: Int,
    /** Left out past the first [MAX]. */
    val tooMany: Int,
) {
    companion object {
        /** The most photos and videos taken from one share. */
        const val MAX = 100

        /** No app's URI comes near it. The list goes on in Allcast's own intents, which Android caps. */
        private const val MAX_LENGTH = 2_048

        private val NOTHING = ShareIntake(emptyList(), 0, 0)

        fun read(intent: Intent?, ownPackage: String): ShareIntake {
            val streams = when (intent?.action) {
                Intent.ACTION_SEND -> attempt { listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)) }
                // The list may hold anything: its elements are looked at one by one below.
                Intent.ACTION_SEND_MULTIPLE -> attempt { IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }
                else -> return NOTHING
            }
            // Some apps fill the clip only.
            val shared: List<*> = streams?.takeIf { it.isNotEmpty() }
                ?: attempt { intent.clipData?.let { clip -> List(clip.itemCount) { clip.getItemAt(it).uri } } }
                ?: return NOTHING
            val all = shared.filterNotNull().distinct()
            val taken = all.filterIsInstance<Uri>().filter { attempt { accepted(it, ownPackage) } == true }
            return ShareIntake(taken.take(MAX), all.size - taken.size, (taken.size - MAX).coerceAtLeast(0))
        }

        private fun accepted(uri: Uri, ownPackage: String): Boolean {
            // « 10@authority » names another profile's provider.
            val authority = uri.authority?.substringAfterLast('@')
            return "content".equals(uri.scheme, ignoreCase = true) && !authority.isNullOrBlank() &&
                authority != ownPackage && !authority.startsWith("$ownPackage.") && uri.toString().length <= MAX_LENGTH
        }

        /** A malformed parcel throws at any read of the intent: then there is nothing there. */
        private fun <T> attempt(block: () -> T?): T? = runCatching(block).getOrNull()
    }
}
