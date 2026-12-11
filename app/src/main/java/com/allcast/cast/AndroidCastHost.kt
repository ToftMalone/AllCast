package com.allcast.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import com.allcast.capture.MirrorService
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.data.SettingsRepository
import com.allcast.data.Thumbnails
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.ScreenSource
import com.allcast.session.MediaPlaybackService
import com.allcast.stream.BytesResource
import com.allcast.stream.ContentUriSource
import com.allcast.stream.HttpLease
import com.allcast.stream.LocalServer
import com.allcast.stream.MimeTypes
import com.allcast.stream.SeekableResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** The controller's Android side: settings, the shared HTTP server, the mirroring and media services, MediaStore. */
class AndroidCastHost(
    override val android: Context,
    private val settingsRepo: SettingsRepository,
    private val thumbnails: Thumbnails,
) : CastHost {
    private val server = LocalServer(android)

    override fun now(): Long = SystemClock.elapsedRealtime()

    override suspend fun settings(): AppSettings = settingsRepo.settings.first()

    override val localAddress: String? get() = server.address

    override suspend fun lease(peer: String?): CastResult<HttpLease> = withContext(Dispatchers.IO) {
        server.lease(peer)?.let { CastResult.Ok(it) } ?: CastResult.Err(CastError.NoWifi)
    }

    override fun hasAudioPermission(): Boolean =
        android.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun prepareCapture() = MirrorService.prepare(android)

    override suspend fun startCapture(grant: ProjectionGrant, source: ScreenSource, soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> {
        val s = settings()
        return MirrorService.start(android, grant, source, soundOnTv, quality, s.maxResolution.lines, s.keepScreenOn)
    }

    override fun stopCapture(capture: CaptureHandle?) = MirrorService.stop(android, capture)

    override suspend fun serveMedia(lease: HttpLease, item: MediaItem): CastResult<RemoteMedia> = withContext(Dispatchers.IO) {
        val uriString = item.uri ?: return@withContext CastResult.Err(CastError.MediaNotSupported("no uri"))
        val uri = Uri.parse(uriString)
        val resolver = android.contentResolver
        // The provider's type, else the file name's (a .mov is video/quicktime, a .3gp video/3gpp), else the usual one.
        val mime = MimeTypes.normalize(resolver.getType(uri)) ?: MimeTypes.forName(item.title)?.takeIf {
            it.startsWith(item.type.name.lowercase().replace("photo", "image") + "/")
        } ?: when (item.type) {
            MediaType.Photo -> "image/jpeg"
            MediaType.Video -> "video/mp4"
            MediaType.Audio -> "audio/mpeg"
        }
        val source = ContentUriSource(resolver, uri)
        if (source.size == 0L) return@withContext CastResult.Err(CastError.MediaNotSupported("empty"))
        val ext = MimeTypes.extension(mime)
        // Each request of the file goes to the journal in full (the TV's Range requests and their throughput).
        val url = lease.publish("media/${item.id}.$ext", SeekableResource(source, mime, logEach = true))
        val dims = if (item.type == MediaType.Audio) null else dimensions(uri)
        // The artwork: the gallery's own thumbnail (a video's frame, an album's cover), as a JPEG.
        val art = runCatching { thumbnails.load(item, ARTWORK_PX) }.getOrNull()?.let { bmp ->
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            lease.publish("art/${item.id}.jpg", BytesResource(out.toByteArray(), "image/jpeg"))
        }
        CastResult.Ok(
            RemoteMedia(
                url = url,
                mimeType = mime,
                type = item.type,
                title = item.title,
                subtitle = item.subtitle.ifEmpty { null },
                artworkUrl = art,
                durationMs = item.durationMs.takeIf { it > 0 } ?: dims?.durationMs,
                sizeBytes = source.size.takeIf { it >= 0 },
                width = dims?.width,
                height = dims?.height,
            ),
        )
    }

    private class Dimensions(val width: Int?, val height: Int?, val durationMs: Long?)

    /** The picture size as shown (MediaStore's width and height, swapped for a 90° or 270° orientation) and duration. */
    private fun dimensions(uri: Uri): Dimensions? = runCatching {
        val cols = arrayOf(MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.ORIENTATION, MediaStore.MediaColumns.DURATION)
        android.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            fun int(i: Int) = if (c.isNull(i)) null else c.getInt(i).takeIf { it > 0 }
            val w = int(0)
            val h = int(1)
            val rotated = (c.takeIf { !it.isNull(2) }?.getInt(2) ?: 0).let { it == 90 || it == 270 }
            val d = if (c.isNull(3)) null else c.getLong(3).takeIf { it > 0 }
            if (rotated) Dimensions(h, w, d) else Dimensions(w, h, d)
        }
    }.getOrNull()

    override fun setMediaActive(active: Boolean) {
        if (active) MediaPlaybackService.start(android) else MediaPlaybackService.stop(android)
    }

    private companion object {
        const val ARTWORK_PX = 512
    }
}
