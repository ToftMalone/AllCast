package com.allcast.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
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
        val mime = MimeTypes.normalize(resolver.getType(uri)) ?: when (item.type) {
            MediaType.Photo -> "image/jpeg"
            MediaType.Video -> "video/mp4"
            MediaType.Audio -> "audio/mpeg"
        }
        val source = ContentUriSource(resolver, uri)
        if (source.size == 0L) return@withContext CastResult.Err(CastError.MediaNotSupported("empty"))
        val ext = MimeTypes.extension(mime)
        val url = lease.publish("media/${item.id}.$ext", SeekableResource(source, mime))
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
                durationMs = item.durationMs.takeIf { it > 0 },
                sizeBytes = source.size.takeIf { it >= 0 },
            ),
        )
    }

    override fun setMediaActive(active: Boolean) {
        if (active) MediaPlaybackService.start(android) else MediaPlaybackService.stop(android)
    }

    private companion object {
        const val ARTWORK_PX = 512
    }
}
