package com.allcast.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.LruCache
import android.util.Size
import androidx.core.net.toUri
import com.allcast.data.Thumbnails
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Asks something of another app's provider, which may never answer: off the main thread, given up after [ms] (null).
 * What the provider keeps busy is then a thread of its own, never the caller. Its errors (their text may name the file)
 * stop here too.
 */
private suspend fun <T : Any> ask(ms: Long, block: (CancellationSignal) -> T?): T? {
    val signal = CancellationSignal()
    val answer = asked.async { runCatching { block(signal) }.getOrNull() }
    try {
        return withTimeoutOrNull(ms) { answer.await() }
    } finally {
        answer.cancel()
        if (!answer.isCompleted) CoroutineScope(Dispatchers.IO).launch { runCatching { signal.cancel() } }
    }
}

/** Threads of their own: providers that never answer do not take those the cast itself runs on. */
private val asked = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(16))

/** Reads what the shared files are from their own providers: never from the intent, and nothing of them is copied. */
class AndroidShareReader(private val context: Context) : ShareReader {
    override suspend fun read(uris: List<String>): List<ShareFacts?> = coroutineScope {
        val end = SystemClock.elapsedRealtime() + ALL_MS
        val gate = Semaphore(AT_ONCE)
        uris.map { u ->
            async {
                gate.withPermit {
                    fun left(most: Long) = minOf(most, end - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                    val uri = u.toUri()
                    val type = ask(left(TYPE_MS)) { typeOf(uri) } ?: return@withPermit null
                    val facts = ask(left(DETAILS_MS)) { signal -> details(uri, type, signal) } ?: ShareFacts(type)
                    if (type == MediaType.Photo || facts.durationMs > 0) facts
                    else facts.copy(durationMs = ask(left(DETAILS_MS)) { duration(uri) } ?: 0)
                }
            }
        }.awaitAll()
    }

    private fun typeOf(uri: Uri): MediaType? {
        val authority = uri.authority?.substringAfterLast('@') ?: return null
        // Allcast's own files, whatever their authority is called.
        if (context.packageManager.resolveContentProvider(authority, 0)?.packageName == context.packageName) return null
        val type = context.contentResolver.getType(uri)?.lowercase() ?: return null
        return when {
            type.startsWith("image/") -> MediaType.Photo
            type.startsWith("video/") -> MediaType.Video
            else -> null
        }
    }

    /** The columns MediaStore and the document providers use; a FileProvider has none of them. */
    private fun details(uri: Uri, type: MediaType, signal: CancellationSignal): ShareFacts? =
        context.contentResolver.query(uri, null, null, null, null, signal)?.use { c ->
            if (!c.moveToFirst()) return@use null
            fun number(column: String): Long = runCatching {
                c.getColumnIndex(column).takeIf { it >= 0 }?.let { c.getLong(it) }
            }.getOrNull()?.takeIf { it > 0 } ?: 0
            val latest = System.currentTimeMillis() + DAY_MS
            fun date(ms: Long) = ms.takeIf { it in 1..latest }
            val changed = date(number("last_modified")) ?: date(number("date_modified").coerceAtMost(latest) * 1000)
            ShareFacts(
                type,
                dateMs = date(number("datetaken")) ?: date(number("date_added").coerceAtMost(latest) * 1000) ?: changed ?: 0,
                durationMs = if (type == MediaType.Video) number("duration").takeIf { it <= DAY_MS } ?: 0 else 0,
                modified = changed ?: 0,
            )
        }

    private fun duration(uri: Uri): Long? = retriever(context, uri) { r ->
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it in 1..DAY_MS }
    }

    private companion object {
        const val AT_ONCE = 4
        const val TYPE_MS = 2_000L
        const val DETAILS_MS = 1_500L
        /** The whole share: whoever has not said what it is by then is left out. */
        const val ALL_MS = 8_000L
        const val DAY_MS = 86_400_000L
    }
}

private fun <T> retriever(context: Context, uri: Uri, block: (MediaMetadataRetriever) -> T): T {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        return block(r)
    } finally {
        runCatching { r.release() }
    }
}

/**
 * The thumbnails of shared files: their provider's, else made from the file (a FileProvider has none for a video). In
 * memory, gone with the share ([clear]).
 */
class ShareThumbnails(private val context: Context) : Thumbnails {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val gate = Semaphore(3)

    private fun side(sizePx: Int) = if (sizePx <= 192) 192 else 384
    private fun key(item: MediaItem, side: Int) = "${item.id}@$side"

    override fun cached(item: MediaItem, sizePx: Int): Bitmap? =
        cache.get(key(item, 384)) ?: cache.get(key(item, side(sizePx)))

    override suspend fun load(item: MediaItem, sizePx: Int): Bitmap? {
        cached(item, sizePx)?.let { return it }
        val side = side(sizePx)
        val uri = item.uri.toUri()
        return gate.withPermit {
            ask(LOAD_MS) { signal ->
                runCatching { context.contentResolver.loadThumbnail(uri, Size(side, side), signal) }.getOrNull()
                    ?: if (item.type == MediaType.Video) frame(uri, side) else picture(uri, side)
            }?.also { cache.put(key(item, side), it) }
        }
    }

    private fun frame(uri: Uri, side: Int): Bitmap? = retriever(context, uri) {
        it.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side)
    }

    private fun picture(uri: Uri, side: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSampleSize((minOf(info.size.width, info.size.height) / side).coerceAtLeast(1))
        }

    fun clear() = cache.evictAll()

    private companion object { const val LOAD_MS = 5_000L }
}

/** The gallery's thumbnails, and the shared files' own. */
class RoutedThumbnails(private val gallery: Thumbnails, private val shared: Thumbnails) : Thumbnails {
    private fun of(item: MediaItem) = if (item.shared) shared else gallery
    override fun cached(item: MediaItem, sizePx: Int) = of(item).cached(item, sizePx)
    override suspend fun load(item: MediaItem, sizePx: Int) = of(item).load(item, sizePx)
}
