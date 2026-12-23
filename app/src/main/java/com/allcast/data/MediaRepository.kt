package com.allcast.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.core.content.ContextCompat
import com.allcast.R
import com.allcast.model.MEDIA_ORDER
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.util.S
import com.allcast.util.mediaTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext

/** How much of the phone's media Allcast may read, for one kind of media. */
enum class MediaAccess {
    /** Everything. */
    Full,
    /** Only the photos and videos the user picked (Android 14 « Select photos and videos »). */
    Partial,
    /** Nothing: not asked yet, or refused. */
    None,
}

/** Thumbnails of media items: a quick look in memory, then a load off the main thread. */
interface Thumbnails {
    /** The thumbnail of [item] already in memory at about [sizePx] or more, if any. */
    fun cached(item: MediaItem, sizePx: Int): Bitmap?

    /** Loads the thumbnail of [item], about [sizePx] square; null when there is none (file gone). */
    suspend fun load(item: MediaItem, sizePx: Int): Bitmap?
}

/** Where the gallery comes from: the phone's MediaStore ([MediaRepository]), or the screenshot tests' fixture. */
interface MediaSource : Thumbnails {
    /** What Allcast may read of [type] now. */
    fun access(type: MediaType): MediaAccess

    /** The items Allcast may see, in the gallery's order ([MEDIA_ORDER]), with their sections in [locale]. */
    suspend fun load(locale: Locale): List<MediaItem>

    /** Something changed among the phone's photos and videos (taken, deleted, downloaded): [load] again. */
    val changes: Flow<Unit>
}

/**
 * The phone's photos and videos, read from MediaStore: newest first, each item in a date section
 * ([mediaSection]). Nothing is copied nor kept: the items hold their content:// URI, in memory only. Only what is on the
 * phone is listed: a photo that is only in the cloud has no entry there.
 */
class MediaRepository(private val context: Context) : MediaSource {

    override fun access(type: MediaType): MediaAccess {
        fun has(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT < 33) return if (has(Manifest.permission.READ_EXTERNAL_STORAGE)) MediaAccess.Full else MediaAccess.None
        val full = when (type) {
            MediaType.Photo -> has(Manifest.permission.READ_MEDIA_IMAGES)
            MediaType.Video -> has(Manifest.permission.READ_MEDIA_VIDEO)
        }
        return when {
            full -> MediaAccess.Full
            Build.VERSION.SDK_INT >= 34 && has(PARTIAL) -> MediaAccess.Partial
            else -> MediaAccess.None
        }
    }

    override suspend fun load(locale: Locale): List<MediaItem> = load(locale, System.currentTimeMillis())

    /** [load] as seen at [now]. */
    suspend fun load(locale: Locale, now: Long): List<MediaItem> = withContext(Dispatchers.IO) {
        val today = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
        val labels = SectionLabels(locale)
        buildList {
            if (access(MediaType.Photo) != MediaAccess.None) addAll(images(today, labels))
            if (access(MediaType.Video) != MediaAccess.None) addAll(videos(today, labels))
        }.sortedWith(MEDIA_ORDER)
    }

    @OptIn(FlowPreview::class)
    override val changes: Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { trySend(Unit) }
        }
        listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI).forEach {
            runCatching { context.contentResolver.registerContentObserver(it, true, observer) }
        }
        awaitClose { context.contentResolver.unregisterContentObserver(observer) }
    }.debounce(CHANGES_SETTLE_MS)

    private fun images(today: LocalDate, labels: SectionLabels): List<MediaItem> {
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
        )
        return query(uri, projection) { c ->
            val id = c.getLong(0)
            val date = dateOf(c, taken = 2, added = 3)
            MediaItem(
                id = id,
                type = MediaType.Photo,
                title = c.getString(1).orEmpty(),
                subtitle = labels.shortDate(date),
                uri = ContentUris.withAppendedId(uri, id).toString(),
                dateMs = date,
                modified = c.getLong(4),
                section = labels.section(date, today),
            )
        }
    }

    private fun videos(today: LocalDate, labels: SectionLabels): List<MediaItem> {
        val uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_MODIFIED,
        )
        return query(uri, projection) { c ->
            val id = c.getLong(0)
            val date = dateOf(c, taken = 2, added = 3)
            val duration = c.getLong(4)
            MediaItem(
                id = id,
                type = MediaType.Video,
                title = c.getString(1).orEmpty(),
                subtitle = S(R.string.media_video_line, labels.shortDate(date), mediaTime(duration)),
                durationMs = duration,
                uri = ContentUris.withAppendedId(uri, id).toString(),
                dateMs = date,
                modified = c.getLong(5),
                section = labels.section(date, today),
            )
        }
    }

    /** When a photo or video was taken, else when it was added. */
    private fun dateOf(c: Cursor, taken: Int, added: Int): Long =
        c.getLong(taken).takeIf { it > 0 } ?: (c.getLong(added) * 1000)

    private fun <T> query(uri: Uri, projection: Array<String>, row: (Cursor) -> T): List<T> =
        runCatching {
            context.contentResolver.query(uri, projection, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                buildList { while (c.moveToNext()) add(row(c)) }
            }.orEmpty()
        }.getOrDefault(emptyList())

    // Thumbnails.

    /** A few hundred thumbnails, within an eighth of the app's memory. */
    private val cache = object : LruCache<String, Bitmap>(minOf(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /**
     * Thumbnails are kept per size bucket (the requested size rounded up to 128, 192, 256, 384 or 512 px), so a small
     * one loaded for the bar is never stretched over a tile. A file edited in place gets a new one.
     */
    private fun bucket(sizePx: Int) = BUCKETS.firstOrNull { sizePx <= it } ?: BUCKETS.last()

    private fun key(item: MediaItem, bucket: Int) = "${item.uri}@${item.modified}@$bucket"

    override fun cached(item: MediaItem, sizePx: Int): Bitmap? =
        BUCKETS.filter { it >= bucket(sizePx) }.firstNotNullOfOrNull { cache.get(key(item, it)) }

    override suspend fun load(item: MediaItem, sizePx: Int): Bitmap? {
        val b = bucket(sizePx)
        val k = key(item, b)
        cache.get(k)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(Uri.parse(item.uri), Size(b, b), null) }
                .getOrNull()
                ?.also { cache.put(k, it) }
        }
    }

    companion object {
        private val BUCKETS = intArrayOf(128, 192, 256, 384, 512)
        /** A burst of photos, or a download, is one change. */
        private const val CHANGES_SETTLE_MS = 500L
        private const val PARTIAL = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"

        /**
         * The permissions the gallery asks for: the photos' and the videos' from Android 13 (with « selected photos and
         * videos » from 14, so the system offers that choice), the storage one before.
         */
        fun permissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                PARTIAL,
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
}

/** The date labels of the gallery in one language. */
class SectionLabels(private val locale: Locale, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val day = DateTimeFormatter.ofPattern(S(R.string.media_section_day_pattern), locale)
    private val month = DateTimeFormatter.ofPattern(S(R.string.media_section_month_pattern), locale)
    private val short = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    private val spoken = DateTimeFormatter.ofPattern(S(R.string.media_spoken_pattern), locale)
    private val spokenYear = DateTimeFormatter.ofPattern(S(R.string.media_spoken_year_pattern), locale)

    /** « 5 déc. 2026 ». */
    fun shortDate(ms: Long): String = short.format(Instant.ofEpochMilli(ms).atZone(zone))

    /** « 5 décembre », with its year when it is not [today]'s: what a tile's description says before the time. */
    fun spokenDate(ms: Long, today: LocalDate): String {
        val date = Instant.ofEpochMilli(ms).atZone(zone)
        return (if (date.year == today.year) spoken else spokenYear).format(date)
    }

    /** The section of something dated [ms] ([mediaSection]). */
    fun section(ms: Long, today: LocalDate): String =
        mediaSection(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate(), today, day, month, locale)
}

/**
 * The gallery section of [date] seen on [today]: « Aujourd’hui », « Hier », then one section per day for a month
 * (« Samedi 5 décembre »), then one per month (« Juillet 2026 »). A date in the future (a clock set wrong) counts as
 * today.
 */
fun mediaSection(date: LocalDate, today: LocalDate, day: DateTimeFormatter, month: DateTimeFormatter, locale: Locale): String {
    val days = ChronoUnit.DAYS.between(date, today)
    val label = when {
        days <= 0L -> S(R.string.media_section_today)
        days == 1L -> S(R.string.media_section_yesterday)
        days < 31L -> day.format(date)
        else -> month.format(date)
    }
    return label.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
}
