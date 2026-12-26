package com.allcast

import android.graphics.Bitmap
import com.allcast.model.FrameArea
import com.allcast.cast.PhotoOnTv
import com.allcast.capture.QualityPolicy
import android.graphics.Rect
import android.graphics.Paint
import android.graphics.Color
import android.graphics.Canvas
import android.os.SystemClock
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus

/**
 * The mockups' content, for the screenshot tests only: the devices and the session they show, seeded into the view
 * model through its test seam (MainViewModel.seed…). The app itself starts with none of it.
 */
object MockupData {
    private val all = setOf(Capability.Mirror)
    private val delayed = setOf(Capability.MirrorDelayed)

    /** The Wi-Fi network of the mockups. */
    const val SSID = "Maison"

    /** Discovery as the mockups' home screen shows it: still searching « Maison ». */
    val discovery = DiscoveryState(ssid = SSID)

    /**
     * The five devices of the mockup's home screen, in states that give the mockup's order once ranked (the living-room
     * TV idle and mirroring with Cast first, so it is « Recommandé »; then the idle Apple TV; then the devices that
     * say nothing of their state). Allcast remembers no device: the mockup's « utilisée hier soir » becomes the
     * state, « Google Cast · prête ».
     */
    fun devices(): List<Device> = listOf(
        Device(
            "tv-salon", "TV du salon – Philips", DeviceKind.Tv,
            listOf(
                Endpoint(Protocol.GoogleCast, "192.168.1.31", 8009, all),
                // A Philips TV's AirPlay receiver: its live screen without FairPlay (the features it publishes).
                Endpoint(
                    Protocol.AirPlay, "192.168.1.31", 7000, all + delayed,
                    attributes = mapOf(
                        "features" to "0x" + java.lang.Long.toHexString(com.allcast.discovery.AirPlayTxt.parseFeatures("0x7F8AD0,0x18BCF46")!!),
                        "deviceId" to "AA:BB:CC:00:00:31",
                    ),
                ),
            ),
            state = DeviceState.Idle,
        ),
        Device(
            "appletv-chambre", "Apple TV Chambre", DeviceKind.SetTopBox,
            listOf(Endpoint(Protocol.AirPlay, "192.168.1.42", 7000, delayed, needsPin = true)),
            state = DeviceState.Idle,
        ),
        Device("chromecast-bureau", "Chromecast Bureau", DeviceKind.Dongle, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.27", 8009, all))),
        Device("freebox", "Freebox Player", DeviceKind.SetTopBox, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.254", 8009, all))),
        Device("tv-cuisine", "TV Cuisine – Samsung", DeviceKind.Tv, listOf(Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror)))),
    )

    /**
     * Not in the mockups: a Fire TV found from its own mDNS announcement, whose Miracast receiver is closed (Wi-Fi
     * Direct does not see it), so its page says what to open on the TV first. Test data, never stored by the app.
     */
    val fireTv = Device(
        "ip:192.168.1.60", "Fire TV Stick 4K", DeviceKind.Unknown,
        listOf(Endpoint(Protocol.Miracast, "192.168.1.60", 0, emptySet())),
        model = "Fire TV", manufacturer = "Amazon", platform = com.allcast.model.TvPlatform.FireTv,
    )

    /**
     * Not in the mockups: a Roku found over SSDP and joined to its Wi-Fi Direct peer (its receiver listens), on
     * according to its device-info. Test data, never stored by the app.
     */
    val roku = Device(
        "mac:B0:A7:37:00:00:61", "Roku Chambre", DeviceKind.SetTopBox,
        listOf(Endpoint(Protocol.Miracast, "192.168.1.61", 0, setOf(Capability.Mirror))),
        state = DeviceState.Idle, model = "Roku Express 4K", manufacturer = "Roku",
        macs = setOf("B0:A7:37:00:00:61"), platform = com.allcast.model.TvPlatform.Roku,
    )

    /**
     * Not in the mockups: a Samsung TV on standby (its own answer gave its
     * standby state; test data, never stored by the app). Shown alone on the home screen and on its page.
     */
    val standbyTv = Device(
        "tv-chambre", "TV Chambre – Samsung", DeviceKind.Tv,
        listOf(
            Endpoint(
                Protocol.AirPlay, "192.168.1.50", 7000, all + delayed,
                attributes = mapOf(
                    "features" to "0x" + java.lang.Long.toHexString(com.allcast.discovery.AirPlayTxt.parseFeatures("0x7F8AD0,0x18BCF46")!!),
                ),
            ),
        ),
        state = DeviceState.Standby,
        manufacturer = "Samsung",
    )

    /**
     * Not in the mockups: a TV whose AirPlay receiver takes only a video stream by URL (HLS: features bits 0 and 4, no
     * live screen), so Allcast mirrors to it 15 to 20 s late.
     */
    val delayedTv = Device(
        "tv-bureau", "TV Bureau – LG", DeviceKind.Tv,
        listOf(Endpoint(Protocol.AirPlay, "192.168.1.60", 7000, delayed, attributes = mapOf("features" to "0x11"))),
        state = DeviceState.Idle,
    )

    /**
     * The mockup's gallery (design/maquette Medias): today, December and the summer of 2025, a few videos among the
     * photos. Dated from [today] so that the first section stays « Aujourd’hui » whatever the day the tests run.
     */
    val gallery: List<Pair<MediaItem, MediaArt>> by lazy {
        val today = java.time.LocalDate.now()
        var id = 100L
        fun at(day: java.time.LocalDate, section: String, hour: Int, minute: Int, art: MediaArt, videoMs: Long? = null): Pair<MediaItem, MediaArt> {
            val ms = day.atTime(hour, minute).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val type = if (videoMs == null) MediaType.Photo else MediaType.Video
            return MediaItem(id--, type, "file", section, videoMs ?: 0, "content://test/$id", ms, section) to art
        }
        val day = java.time.LocalDate.of(2025, 12, 5)
        val summer = java.time.LocalDate.of(2025, 8, 14)
        listOf(
            at(today, "Aujourd’hui", 0, 3, MediaArt.Tree),
            at(today, "Aujourd’hui", 0, 2, MediaArt.Cat),
            at(today, "Aujourd’hui", 0, 1, MediaArt.Cake, videoMs = 134_000),
            at(day, "Décembre 2025", 18, 40, MediaArt.City),
            at(day, "Décembre 2025", 17, 12, MediaArt.Sunset),
            at(day, "Décembre 2025", 14, 32, MediaArt.Hills),
            at(day, "Décembre 2025", 14, 31, MediaArt.Flowers),
            at(day, "Décembre 2025", 11, 5, MediaArt.Puppy),
            at(day, "Décembre 2025", 9, 20, MediaArt.Lake),
            at(summer, "Août 2025", 16, 0, MediaArt.Beach, videoMs = 511_000),
            at(summer, "Août 2025", 15, 0, MediaArt.Sunset),
            at(summer, "Août 2025", 14, 0, MediaArt.Hills),
        )
    }

    /** A gallery of [count] photos, ten a day, for its opening place and its scroll handle. */
    fun longGallery(count: Int): List<Pair<MediaItem, MediaArt>> {
        val arts = listOf(MediaArt.Tree, MediaArt.Cat, MediaArt.City, MediaArt.Sunset, MediaArt.Lake, MediaArt.Beach)
        val end = java.time.LocalDateTime.of(2026, 6, 30, 20, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        return List(count) { i ->
            val ms = end - (i / 10) * 86_400_000L - (i % 10) * 60_000L
            MediaItem(count - i.toLong(), MediaType.Photo, "file", "", 0, "content://test/$i", ms, "Jour ${i / 10 + 1}") to arts[i % arts.size]
        }
    }

    /** The mockup's mountain lake, the picture of the session's preview. */
    val screenPicture: Bitmap by lazy { MediaArt.Lake.toBitmap() }

    /**
     * The figures of the mockup's « Infos techniques », at 30 fps (the mockup's 60 predates « Auto », which the seeded
     * quality is and which sends at most 30 fps).
     */
    val stats = SessionStats(1080, 30, 8.4, 120)

    /** « Max » in 4K at 60 fps, HEVC (not in the mockups): the TV took the HEVC stream the phone offered. */
    val statsHevc = SessionStats(2160, 60, 19.6, 110, com.allcast.model.VideoCodec.Hevc)

    /**
     * A crash of an earlier run, for the technical journal (not in the mockups): a made-up failure of the AirPlay
     * session's thread, as CrashLog writes it (addresses already scrubbed). Only the screenshots show it.
     */
    val crash: com.allcast.cast.CrashLog.Crash by lazy {
        val at = java.time.LocalDateTime.of(2026, 12, 11, 20, 58, 3).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val message = "Socket closed while reading the reply of <ip>:7000"
        com.allcast.cast.CrashLog.Crash(
            at, "0.7", "DefaultDispatcher-worker-3", "java.lang.IllegalStateException", message,
            listOf(
                "java.lang.IllegalStateException: $message",
                "\tat com.allcast.protocol.airplay.AirPlaySession.readReply(AirPlaySession.kt:412)",
                "\tat com.allcast.protocol.airplay.AirPlaySession.feedback(AirPlaySession.kt:388)",
                "\tat com.allcast.protocol.airplay.AirPlaySession\$keepAlive\$1.invokeSuspend(AirPlaySession.kt:201)",
                "\tat kotlin.coroutines.jvm.internal.BaseContinuationImpl.resumeWith(ContinuationImpl.kt:33)",
                "\tat kotlinx.coroutines.DispatchedTask.run(DispatchedTask.kt:100)",
                "\tat kotlinx.coroutines.scheduling.CoroutineScheduler\$Worker.run(CoroutineScheduler.kt:586)",
                "Caused by: java.net.SocketException: Connection reset",
                "\tat java.net.SocketInputStream.read(SocketInputStream.java:186)",
                "\tat com.allcast.protocol.airplay.Rtsp.readLine(Rtsp.kt:77)",
                "\t... 6 more",
            ).joinToString("\n"),
        )
    }
}

/** Seeds the mockups' devices and discovery (what most screens show). */
fun MainViewModel.seedMockup() {
    seedDevices(MockupData.devices(), MockupData.discovery)
}

/**
 * Seeds a mirroring session on [id] (Google Cast for the living-room TV) as the protocol would report it: started
 * [elapsedMs] ago, in [status], with the mockup's figures and picture; then opens its page.
 */
fun MainViewModel.seedMockupSession(
    id: String,
    elapsedMs: Long,
    status: SessionStatus = SessionStatus.Live,
    pauseReason: com.allcast.model.PauseReason? = null,
    tvCard: Boolean? = null,
    privateGuard: com.allcast.model.PrivateGuard = com.allcast.model.PrivateGuard.Off,
    privateApp: String? = null,
    preview: Bitmap = MockupData.screenPicture,
    reach: com.allcast.model.QualityReach? = null,
    stats: SessionStats = MockupData.stats,
    auto: com.allcast.model.AutoLevel? = null,
    /** The attempt under way when [status] is Lost, 0 when none is. */
    retry: Int = 2,
    awaitsWifi: Boolean = false,
) {
    val d = device(id) ?: error("No device $id")
    val now = SystemClock.elapsedRealtime()
    seedSession(
        ScreenSession(
            id, d.mirrorProtocol!!, ScreenSource.WholeScreen, now - elapsedMs,
            status = status,
            pausedSince = if (status == SessionStatus.Paused) now else null,
            stats = stats,
            retry = if (status == SessionStatus.Lost) retry else 0,
            awaitsWifi = awaitsWifi,
            pauseReason = pauseReason,
            tvCard = tvCard,
            privateGuard = privateGuard,
            privateApp = privateApp,
            reach = reach,
            auto = auto,
        ),
        preview,
    )
    navigate { NavState(selected = id, page = Page.Session) }
}

/**
 * Seeds a cast of photos and videos on [id], as the core would report it, with [gallery] on the phone, then opens the
 * gallery's page.
 */
fun MainViewModel.seedMockupMedia(
    media: MediaOnTv = MediaOnTv(),
    id: String = "tv-salon",
    status: SessionStatus = SessionStatus.Live,
    pauseReason: PauseReason? = null,
    gallery: FakeGallery = FakeGallery(MockupData.gallery),
    preview: Bitmap? = null,
    soundOnTv: Boolean = true,
    elapsedMs: Long = 60_000,
    page: Page = Page.Gallery,
    /** The attempt under way when [status] is Lost, 0 once they are over. */
    retry: Int = 2,
    awaitsWifi: Boolean = false,
) {
    val d = device(id) ?: error("No device $id")
    val protocol = d.mirrorProtocol!!
    val now = SystemClock.elapsedRealtime()
    seedGallery(gallery)
    seedMediaOnTv(media)
    seedSession(
        ScreenSession(
            id, protocol, ScreenSource.Media, now - elapsedMs,
            status = status, pausedSince = if (status == SessionStatus.Paused) now else null, pauseReason = pauseReason,
            stats = MockupData.stats, retry = if (status == SessionStatus.Lost) retry else 0, awaitsWifi = awaitsWifi, soundOnTv = soundOnTv,
            tvCard = true, delayed = d.mirrorChoiceDelayed(),
        ),
        preview,
    )
    navigate { NavState(selected = id, page = page) }
}

/** The photo [index] of the mockup's gallery as the core gives it once on the TV: [width] × [height] in the TV's frame. */
fun mockupPhoto(index: Int = 4, width: Int = 4000, height: Int = 3000, refused: Boolean = false): PhotoOnTv {
    val (item, art) = MockupData.gallery[index]
    val r = QualityPolicy.fit(width, height, 1920, 1080)
    val frame = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
    Canvas(frame).apply {
        drawColor(Color.BLACK)
        val picture = art.toBitmap(maxOf(r.width, r.height))
        drawBitmap(picture, null, Rect(r.x, r.y, r.x + r.width, r.y + r.height), Paint(Paint.FILTER_BITMAP_FLAG))
    }
    return PhotoOnTv(item, frame, FrameArea(r.x / 1920f, r.y / 1080f, r.width / 1920f, r.height / 1080f), refused = refused)
}

/** Seeds a cast with that photo on the TV and opens the photo's page. */
fun MainViewModel.seedMockupPhoto(
    photo: PhotoOnTv = mockupPhoto(), id: String = "tv-salon", status: SessionStatus = SessionStatus.Live, pauseReason: PauseReason? = null,
) {
    seedMockupMedia(MediaOnTv(item = photo.item), id = id, status = status, pauseReason = pauseReason, page = Page.Photo)
    seedPhotoOnTv(photo)
}

private fun Device.mirrorChoiceDelayed() = endpoints.none { Capability.Mirror in it.capabilities }
