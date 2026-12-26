package com.allcast.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import com.allcast.capture.MirrorService
import com.allcast.capture.QualityPolicy
import com.allcast.capture.VideoEncoder
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.data.SettingsRepository
import com.allcast.model.Device
import com.allcast.model.ScreenSource
import com.allcast.stream.HttpLease
import com.allcast.stream.LocalServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/**
 * The controller's Android side: settings, the shared HTTP server, the mirroring service, the Wi-Fi network the
 * sockets go through. [discovered]: discovery's list as it updates (read when first needed).
 */
class AndroidCastHost(
    override val android: Context,
    private val settingsRepo: SettingsRepository,
    private val discovered: (() -> Flow<List<Device>>)? = null,
) : CastHost {
    private val server = LocalServer(android)

    override fun now(): Long = SystemClock.elapsedRealtime()

    override val phone: PhoneSignals = AndroidPhoneSignals(android)

    override suspend fun settings(): AppSettings = settingsRepo.settings.first()

    override val localAddress: String? get() = server.address

    override suspend fun lease(peer: String?): CastResult<HttpLease> = withContext(Dispatchers.IO) {
        server.lease(peer)?.let { CastResult.Ok(it) } ?: CastResult.Err(CastError.NoWifi)
    }

    private val hotspotTvs = HotspotTvs()

    override fun network(peer: String?): CastNetwork? = hotspotTvs.settle(peer, AndroidCastNetwork.find(android, peer))

    /**
     * Nothing for a TV on the phone's own hotspot, also once the hotspot is off: the phone may be on no Wi-Fi at all
     * then, which is not why the TV is lost.
     */
    override fun phoneOnLan(peer: String?): Flow<Boolean> = if (peer in hotspotTvs) emptyFlow() else phoneLan(android)

    override val devices: Flow<List<Device>> by lazy { discovered?.invoke() ?: flowOf(emptyList()) }

    override fun hasAudioPermission(): Boolean =
        android.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun prepareCapture() = MirrorService.prepare(android)

    override suspend fun startCapture(grant: ProjectionGrant, source: ScreenSource, soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> {
        val s = settings()
        return MirrorService.start(android, grant, source, soundOnTv, quality, lines(s), s.keepScreenOn)
    }

    override suspend fun startMedia(soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> =
        MirrorService.startMedia(android, soundOnTv, quality, lines(settings()))

    // « Max » goes past the « Résolution maximale » setting: so does its test.
    override suspend fun startTest(quality: Quality): CastResult<CaptureHandle> =
        MirrorService.startTest(android, quality, if (quality == Quality.Max) QualityPolicy.MAX_LINES else lines(settings()))

    /**
     * The most lines to send. A 4K setting on a phone that cannot make 4K (Settings then shows and means 1080p): 1080
     * lines at most, not whatever its encoder and screen would reach between 1080 and 2160.
     */
    private fun lines(s: AppSettings): Int =
        s.maxResolution.lines.let { if (it > 1080 && !VideoEncoder.canMake4k(android)) 1080 else it }

    override fun stopCapture(capture: CaptureHandle?) = MirrorService.stop(android, capture)
}
