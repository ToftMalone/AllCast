package com.allcast.demo

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.Protocol

/**
 * Demo content of the first build (step 1 of the plan): the devices, photos and songs of the mockups, so every screen
 * can be shown before discovery and casting exist. Nothing here reaches the network. Each later step replaces one part
 * with the real thing (discovery, then each protocol).
 */
object DemoData {
    private val all = setOf(Capability.Mirror, Capability.Video, Capability.Audio, Capability.Photo)

    /** The five devices of the mockup's home screen, the first one used "yesterday evening". */
    fun devices(now: Long): List<Device> {
        val yesterdayEvening = java.util.Calendar.getInstance().apply {
            timeInMillis = now
            add(java.util.Calendar.DAY_OF_YEAR, -1)
            set(java.util.Calendar.HOUR_OF_DAY, 21)
            set(java.util.Calendar.MINUTE, 12)
        }.timeInMillis
        return listOf(
            Device(
                "tv-salon", "TV du salon – Philips", "Salon", DeviceKind.Tv,
                listOf(
                    Endpoint(Protocol.GoogleCast, "192.168.1.31", 8009, all),
                    Endpoint(Protocol.Dlna, "192.168.1.31", 49152, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo)),
                ),
                lastUsedAt = yesterdayEvening, favorite = true,
            ),
            Device(
                "appletv-chambre", "Apple TV Chambre", "Chambre", DeviceKind.SetTopBox,
                listOf(Endpoint(Protocol.AirPlay, "192.168.1.42", 7000, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo), needsPin = true)),
            ),
            Device(
                "chromecast-bureau", "Chromecast Bureau", "Bureau", DeviceKind.Dongle,
                listOf(Endpoint(Protocol.GoogleCast, "192.168.1.27", 8009, all)),
            ),
            Device(
                "freebox", "Freebox Player", "Salon", DeviceKind.SetTopBox,
                listOf(Endpoint(Protocol.Dlna, "192.168.1.254", 52424, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo))),
                favorite = true,
            ),
            Device(
                "tv-cuisine", "TV Cuisine – Samsung", "Cuisine", DeviceKind.Tv,
                listOf(Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))),
            ),
        )
    }

    /** Wi-Fi network name shown while searching. */
    const val SSID = "Maison"

    /** The gallery of the Médias tab (photos grouped by day, as in the mockup), plus a few videos and songs. */
    val media: List<MediaItem> = buildList {
        val today = "Aujourd’hui"
        val saturday = "Samedi 5 décembre"
        val biarritz = "Août · Biarritz"
        var id = 1L
        fun photo(section: String, a: Long, b: Long, art: String) =
            add(MediaItem(id++, MediaType.Photo, art, section, palette = a to b, section = section))
        // The mockup's twelve pictures, in its order (the key names the drawing, ui/media/MediaArt.kt).
        photo(today, 0xFF22394A, 0xFF2F7A4E, "tree")
        photo(today, 0xFFE9DCCB, 0xFF4A3F3A, "cat")
        photo(today, 0xFFF7D6E0, 0xFFF29CB6, "cake")
        photo(saturday, 0xFF23284A, 0xFF3A4170, "city")
        photo(saturday, 0xFFF9B27A, 0xFF5A4B7A, "sunset")
        photo(saturday, 0xFFF6E7C8, 0xFF4E8A4A, "hills")
        photo(saturday, 0xFFFDE7EE, 0xFFF48FB1, "flowers")
        photo(saturday, 0xFFCFE8D8, 0xFFC9935F, "puppy")
        photo(saturday, 0xFFCFE3F5, 0xFF5B6F9A, "lake")
        photo(biarritz, 0xFF9ED3F0, 0xFF3A86C8, "beach")
        photo(biarritz, 0xFFF9B27A, 0xFF5A4B7A, "sunset")
        photo(biarritz, 0xFFF6E7C8, 0xFF4E8A4A, "hills")
        add(MediaItem(100, MediaType.Video, "Vacances à Biarritz", "Vidéo · août · 8:31 · Full HD", 511_000, palette = 0xFF9ED3F0 to 0xFF3A86C8, section = biarritz))
        add(MediaItem(101, MediaType.Video, "Anniversaire de Léa", "Vidéo · juillet · 3:05 · Full HD", 185_000, palette = 0xFFFFD9E0 to 0xFF8C4A5A, section = "Juillet"))
        add(MediaItem(102, MediaType.Video, "Randonnée au lac", "Vidéo · juin · 12:40 · 4K", 760_000, palette = 0xFFCFE3F5 to 0xFF5B6F9A, section = "Juin"))
        add(MediaItem(200, MediaType.Audio, "Clair de lune", "Debussy · Suite bergamasque", 302_000, palette = 0xFFE6DEFF to 0xFF5E4DB2, section = "Titres"))
        add(MediaItem(201, MediaType.Audio, "Gymnopédie n° 1", "Satie · Trois Gymnopédies", 205_000, palette = 0xFFB2F1BA to 0xFF2F6A3E, section = "Titres"))
        add(MediaItem(202, MediaType.Audio, "Le Cygne", "Saint-Saëns · Le Carnaval des animaux", 190_000, palette = 0xFF9CF1F0 to 0xFF006A6A, section = "Titres"))
    }

    /**
     * Media results of the mockup's Recherche (query « salon ») that are not in the gallery: an album, a video and a
     * playlist. Searched with [media] until the phone's own library is read.
     */
    val searchMedia: List<MediaItem> = listOf(
        MediaItem(300, MediaType.Photo, "Déco du salon", "Album · 24 photos", palette = 0xFFFDE7EE to 0xFFF48FB1, section = "Albums"),
        MediaItem(301, MediaType.Video, "Anniversaire au salon", "Vidéo · 3:42 · samedi 5 déc.", 222_000, palette = 0xFFF7D6E0 to 0xFFE8B4C4, section = "Samedi 5 décembre"),
        MediaItem(302, MediaType.Audio, "Salon jazz", "Playlist · 18 titres", palette = 0xFF2B2320 to 0xFFE3A75B, section = "Playlists"),
    )
}
