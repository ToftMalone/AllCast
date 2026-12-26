package com.allcast

import android.graphics.Bitmap
import android.os.SystemClock
import com.allcast.cast.CastController
import com.allcast.cast.CastControllerTest
import com.allcast.cast.CastRegistry
import com.allcast.cast.CastResult
import com.allcast.data.Thumbnails
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.share.ShareFacts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** What the tests' « other app » shares: « photo… » and « video… » (its length in seconds after « - »), anything else is neither. */
internal fun shareFacts(uri: String): ShareFacts? {
    val name = uri.substringAfterLast('/')
    return when {
        name.startsWith("photo") -> ShareFacts(MediaType.Photo)
        name.startsWith("video") -> ShareFacts(MediaType.Video, durationMs = (name.substringAfter('-', "0").toLong()) * 1000)
        else -> null
    }
}

/** The pictures of what is shared in the tests. */
internal class ShareArt : Thumbnails {
    private val arts = listOf(MediaArt.Lake, MediaArt.Cat, MediaArt.Beach, MediaArt.Cake, MediaArt.Hills)
    private val made = HashMap<MediaArt, Bitmap>()
    override fun cached(item: MediaItem, sizePx: Int): Bitmap =
        arts[(item.uri.last().code) % arts.size].let { a -> made.getOrPut(a) { a.toBitmap(256) } }
    override suspend fun load(item: MediaItem, sizePx: Int) = cached(item, sizePx)
}

/** The real core over the core tests' fake phone and TV ([MediaCastApp]), and another app's files. */
class ShareApp : FakeApp() {
    /** While set, the TV does not answer a connection. */
    var gate: CompletableDeferred<Unit>? = null
    internal val host = CastControllerTest.FakeHost(SystemClock::elapsedRealtime)
    internal val protocol = CastControllerTest.FakeProtocol(behaviour = {
        gate?.await()
        CastResult.Ok(CastControllerTest.FakeConnection())
    })
    override val cast by lazy {
        CastController(host, CastRegistry(listOf(protocol)), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }
    /** While set, the other app does not answer. */
    var reading: CompletableDeferred<Unit>? = null
    override val share by lazy { shareDesk { uris -> reading?.await(); uris.map(::shareFacts) } }
    override val shareThumbnails: Thumbnails by lazy { ShareArt() }

    /** The files Allcast was not given the right to read (Robolectric answers nothing). */
    var denied = emptySet<android.net.Uri>()
    override fun checkUriPermissions(uris: List<android.net.Uri>, pid: Int, uid: Int, modeFlags: Int) =
        IntArray(uris.size) { if (uris[it] in denied) -1 else 0 }

    fun shown() = host.capture?.trace.orEmpty().filter { it.startsWith("show") }
}
