package com.allcast

import com.allcast.data.MediaAccess
import com.allcast.data.MediaSource
import com.allcast.discovery.Discovery
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.model.MEDIA_ORDER
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.update.AppUpdater
import java.util.Locale
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** The application of the Robolectric tests: nothing reaches the network. */
open class FakeApp : AllcastApplication() {
    /** How many update checks were asked for: none reaches GitHub. */
    var updateChecks = 0

    /** What the background search finds. */
    var newer: () -> com.allcast.update.UpdateInfo? = { null }

    override val updater by lazy {
        object : AppUpdater(this@FakeApp, BuildConfig.VERSION_NAME) {
            override suspend fun check() { updateChecks++ }
            override suspend fun findNewer() = newer()
        }
    }

    override val discovery by lazy { FakeDiscovery() }

    /** The phone's photos and videos: none, all readable (seedMockupMedia puts the mockups' there). */
    override val gallery by lazy { FakeGallery() }

    /** The Wi-Fi link a reading gives: none by default (the screenshots seed one when they show it). */
    @Volatile var wifiReading: com.allcast.model.WifiLink? = null

    /** The peers the Wi-Fi link was read towards, in order. */
    val wifiReads: MutableList<String?> = java.util.Collections.synchronizedList(ArrayList())

    override val wifiLink by lazy { com.allcast.data.WifiLinkSource { peer -> wifiReads += peer; wifiReading } }
}

/** The gallery of the tests: [items] with the pictures drawn for them, and what may be read of them. Nothing of MediaStore. */
class FakeGallery(
    var items: List<Pair<MediaItem, MediaArt>> = emptyList(),
    var photos: MediaAccess = MediaAccess.Full,
    var videos: MediaAccess = MediaAccess.Full,
) : MediaSource {
    private val bitmaps = HashMap<MediaArt, android.graphics.Bitmap>()

    /** How many times it was read; [changes] tells one more. */
    var reads = 0
    override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    override fun access(type: MediaType) = if (type == MediaType.Photo) photos else videos

    override suspend fun load(locale: Locale): List<MediaItem> {
        reads++
        return items.map { it.first }.filter { access(it.type) != MediaAccess.None }.sortedWith(MEDIA_ORDER)
    }

    override fun cached(item: MediaItem, sizePx: Int) =
        items.firstOrNull { it.first.same(item) }?.let { (_, art) -> bitmaps.getOrPut(art) { art.toBitmap(256) } }

    override suspend fun load(item: MediaItem, sizePx: Int) = cached(item, sizePx)
}

/**
 * Discovery for the tests: reports what [snapshot] is set to (at first, a search that has just started on a Wi-Fi
 * network with nothing found yet), and counts the calls. No socket, no Wi-Fi Direct.
 */
class FakeDiscovery : Discovery {
    override val snapshot = MutableStateFlow(DiscoverySnapshot(live = true))
    var refreshes = 0
    var castingNow = false

    override fun start() = Unit
    override fun stop() = Unit
    override fun refresh() { refreshes++ }
    override fun setCasting(casting: Boolean) { castingNow = casting }
    /** The Cast receiver statuses handed over, in order. */
    val castStatuses = ArrayList<Pair<String, com.allcast.discovery.CastReceiverStatus>>()
    override fun onCastStatus(castId: String, status: com.allcast.discovery.CastReceiverStatus) { castStatuses += castId to status }
}

/**
 * The application with no protocol registered: what the pages say while a device has no protocol Allcast can cast
 * with (« Aucun protocole de cet appareil ne peut recevoir l’écran »), instead of pretending.
 */
class NoProtocolApp : FakeApp() {
    override val cast by lazy {
        com.allcast.cast.CastController(
            com.allcast.cast.AndroidCastHost(this, settings),
            com.allcast.cast.CastRegistry(emptyList()),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        )
    }
}
