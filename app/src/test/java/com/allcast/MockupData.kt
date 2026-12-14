package com.allcast

import android.graphics.Bitmap
import android.os.SystemClock
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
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
     * Not in the mockups: a Samsung TV on standby that Allcast can wake (its own answer gave its Wi-Fi MAC and its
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
        wake = com.allcast.model.WakeTarget("A0:B1:C2:D3:E4:F5", "192.168.1.50", com.allcast.model.WakeSource.Samsung),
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

    /** The mockup's mountain lake, the picture of the session's preview. */
    val screenPicture: Bitmap by lazy { MockupArt.Lake.toBitmap() }

    /** The figures of the mockup's « Infos techniques ». */
    val stats = SessionStats(1080, 60, 8.4, 120)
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
) {
    val d = device(id) ?: error("No device $id")
    val now = SystemClock.elapsedRealtime()
    seedSession(
        ScreenSession(
            id, d.mirrorProtocol!!, ScreenSource.WholeScreen, now - elapsedMs,
            status = status,
            pausedSince = if (status == SessionStatus.Paused) now else null,
            stats = MockupData.stats,
            retry = if (status == SessionStatus.Lost) 2 else 0,
            pauseReason = pauseReason,
            tvCard = tvCard,
            privateGuard = privateGuard,
            privateApp = privateApp,
        ),
        preview,
    )
    navigate { NavState(selected = id, page = Page.Session) }
}

/**
 * Seeds a session mirroring to two TVs (feature 23): the living-room TV on Google Cast and [second] (the Chromecast
 * of the study by default, or the bedroom Apple TV on its delayed AirPlay stream), started [elapsedMs] ago; the
 * second TV in [secondLink] (and its [secondRetry] attempt when lost). Then opens [page].
 */
fun MainViewModel.seedMockupTwoTvs(
    elapsedMs: Long,
    second: String = "chromecast-bureau",
    secondLink: com.allcast.model.TvLinkState = com.allcast.model.TvLinkState.Live,
    secondRetry: Int = 0,
    status: SessionStatus = SessionStatus.Live,
    preview: Bitmap = MockupData.screenPicture,
    page: Page = Page.Session,
) {
    val now = SystemClock.elapsedRealtime()
    val lost = status == SessionStatus.Lost
    val first = com.allcast.model.SessionTv(
        "tv-salon", com.allcast.model.Protocol.GoogleCast,
        link = if (lost) com.allcast.model.TvLinkState.Lost else com.allcast.model.TvLinkState.Live,
        soundCarried = true, latencyMs = 120,
    )
    val other = device(second) ?: error("No device $second")
    val delayed = other.mirrorProtocol == com.allcast.model.Protocol.AirPlay
    val tv2 = com.allcast.model.SessionTv(
        second, other.mirrorProtocol!!,
        link = if (lost) com.allcast.model.TvLinkState.Lost else secondLink,
        retry = secondRetry, delayed = delayed,
        soundCarried = if (delayed) false else true,
        latencyMs = if (delayed) null else 140,
    )
    seedSession(
        ScreenSession(
            tvs = listOf(first, tv2), source = ScreenSource.WholeScreen, startedAt = now - elapsedMs,
            status = status, stats = MockupData.stats,
        ),
        preview,
    )
    navigate { NavState(selected = "tv-salon", page = page) }
}
