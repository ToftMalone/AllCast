package com.allcast

import android.graphics.Bitmap
import android.os.SystemClock
import com.allcast.data.MediaAccess
import com.allcast.data.MediaSource
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.PlayerState
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import java.util.Locale

/**
 * The mockups' content, for the screenshot tests only: the devices, photos and songs they show, seeded into the view
 * model through its test seam (MainViewModel.seed…). The app itself starts with none of it.
 */
object MockupData {
    private val all = setOf(Capability.Mirror, Capability.Video, Capability.Audio, Capability.Photo)
    private val delayed = setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo)

    /** The Wi-Fi network of the mockups. */
    const val SSID = "Maison"

    /** Discovery as the mockups' home screen shows it: still searching « Maison ». */
    val discovery = DiscoveryState(ssid = SSID)

    /** The five devices of the mockup's home screen, the first one used "yesterday evening". */
    fun devices(now: Long = System.currentTimeMillis()): List<Device> {
        val yesterdayEvening = java.util.Calendar.getInstance().apply {
            timeInMillis = now
            add(java.util.Calendar.DAY_OF_YEAR, -1)
            set(java.util.Calendar.HOUR_OF_DAY, 21)
            set(java.util.Calendar.MINUTE, 12)
        }.timeInMillis
        return listOf(
            Device(
                "tv-salon", "TV du salon – Philips", DeviceKind.Tv,
                listOf(
                    Endpoint(Protocol.GoogleCast, "192.168.1.31", 8009, all),
                    Endpoint(Protocol.Dlna, "192.168.1.31", 49152, delayed),
                ),
                lastUsedAt = yesterdayEvening,
            ),
            Device(
                "appletv-chambre", "Apple TV Chambre", DeviceKind.SetTopBox,
                listOf(Endpoint(Protocol.AirPlay, "192.168.1.42", 7000, delayed, needsPin = true)),
            ),
            Device("chromecast-bureau", "Chromecast Bureau", DeviceKind.Dongle, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.27", 8009, all))),
            Device("freebox", "Freebox Player", DeviceKind.SetTopBox, listOf(Endpoint(Protocol.Dlna, "192.168.1.254", 52424, delayed))),
            Device("tv-cuisine", "TV Cuisine – Samsung", DeviceKind.Tv, listOf(Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror)))),
        )
    }

    /** The Médias tab's gallery: twelve pictures grouped by day, as in the mockup, plus a few videos and songs. */
    val gallery: List<Pair<MediaItem, MediaArt>> = buildList {
        val today = "Aujourd’hui"
        val saturday = "Samedi 5 décembre"
        val biarritz = "Août · Biarritz"
        var id = 1L
        fun photo(section: String, art: MediaArt) = add(MediaItem(id++, MediaType.Photo, "Photo", section, section = section) to art)
        photo(today, MediaArt.Tree)
        photo(today, MediaArt.Cat)
        photo(today, MediaArt.Cake)
        photo(saturday, MediaArt.City)
        photo(saturday, MediaArt.Sunset)
        photo(saturday, MediaArt.Hills)
        photo(saturday, MediaArt.Flowers)
        photo(saturday, MediaArt.Puppy)
        photo(saturday, MediaArt.Lake)
        photo(biarritz, MediaArt.Beach)
        photo(biarritz, MediaArt.Sunset)
        photo(biarritz, MediaArt.Hills)
        add(MediaItem(100, MediaType.Video, "Vacances à Biarritz", "Vidéo · août · 8:31 · Full HD", 511_000, section = biarritz) to MediaArt.Beach)
        add(MediaItem(101, MediaType.Video, "Anniversaire de Léa", "Vidéo · juillet · 3:05 · Full HD", 185_000, section = "Juillet") to MediaArt.Cake)
        add(MediaItem(102, MediaType.Video, "Randonnée au lac", "Vidéo · juin · 12:40 · 4K", 760_000, section = "Juin") to MediaArt.Lake)
        add(MediaItem(200, MediaType.Audio, "Clair de lune", "Debussy · Suite bergamasque", 302_000, section = "Titres") to MediaArt.Vinyl)
        add(MediaItem(201, MediaType.Audio, "Gymnopédie n° 1", "Satie · Trois Gymnopédies", 205_000, section = "Titres") to MediaArt.Vinyl)
        add(MediaItem(202, MediaType.Audio, "Le Cygne", "Saint-Saëns · Le Carnaval des animaux", 190_000, section = "Titres") to MediaArt.Vinyl)
    }

    /** Results of the mockup's Recherche (« salon ») that are not in the gallery: an album, a video and a playlist. */
    val searchExtras: List<Pair<MediaItem, MediaArt>> = listOf(
        MediaItem(300, MediaType.Photo, "Déco du salon", "Album · 24 photos", section = "Albums") to MediaArt.Flowers,
        MediaItem(301, MediaType.Video, "Anniversaire au salon", "Vidéo · 3:42 · samedi 5 déc.", 222_000, section = "Samedi 5 décembre") to MediaArt.Cake,
        MediaItem(302, MediaType.Audio, "Salon jazz", "Playlist · 18 titres", section = "Playlists") to MediaArt.Vinyl,
    )

    fun item(id: Long): MediaItem = (gallery + searchExtras).first { it.first.id == id }.first

    /** The mockup's mountain lake, the picture of the session's preview. */
    val screenPicture: Bitmap by lazy { MediaArt.Lake.toBitmap() }

    /** The figures of the mockup's « Infos techniques ». */
    val stats = SessionStats(1080, 60, 8.4, 120)
}

/** The mockups' gallery as the view model's media source: everything allowed, thumbnails drawn from [MediaArt]. */
class MockupMedia(private val items: List<Pair<MediaItem, MediaArt>>) : MediaSource {
    private val bitmaps = HashMap<Long, Bitmap>()

    override fun access(type: MediaType) = MediaAccess.Full

    override suspend fun load(locale: Locale): List<MediaItem> = items.map { it.first }

    override fun cached(item: MediaItem, sizePx: Int): Bitmap? =
        items.firstOrNull { it.first.id == item.id }?.let { (_, art) -> bitmaps.getOrPut(item.id) { art.toBitmap() } }

    override suspend fun load(item: MediaItem, sizePx: Int): Bitmap? = cached(item, sizePx)
}

/** Seeds the mockups' devices, discovery and gallery (what most screens show). */
fun MainViewModel.seedMockup(media: List<Pair<MediaItem, MediaArt>> = MockupData.gallery) {
    seedDevices(MockupData.devices(), MockupData.discovery)
    seedMedia(MockupMedia(media))
}

/**
 * Seeds a mirroring session on [id] (Google Cast for the living-room TV) as the protocol would report it: started
 * [elapsedMs] ago, in [status], with the mockup's figures and picture; then opens its page.
 */
fun MainViewModel.seedMockupSession(id: String, elapsedMs: Long, status: SessionStatus = SessionStatus.Live) {
    val d = device(id) ?: error("No device $id")
    val now = SystemClock.elapsedRealtime()
    seedSession(
        ScreenSession(
            id, d.mirrorProtocol!!, ScreenSource.WholeScreen, now - elapsedMs,
            status = status,
            pausedSince = if (status == SessionStatus.Paused) now else null,
            stats = MockupData.stats,
            retry = if (status == SessionStatus.Lost) 2 else 0,
        ),
        MockupData.screenPicture,
    )
    navigate { NavState(selected = id, page = Page.Session) }
}

/** Seeds [item] playing on [deviceId] at [positionMs] (it plays on from there), as the protocol would report it. */
fun MainViewModel.seedMockupPlayer(item: MediaItem, deviceId: String, positionMs: Long) {
    val d = device(deviceId) ?: error("No device $deviceId")
    seedPlayer(PlayerState(deviceId, d.best(Capability.Video)!!, item, positionMs, playing = true, volume = 0.6f, positionAt = SystemClock.elapsedRealtime()))
}
