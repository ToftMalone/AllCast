package com.allcast.share

import com.allcast.R
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.util.S
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** The photos and videos another app shared, in the order it gave. */
data class Share(
    val items: List<MediaItem>,
    /** Left out: neither a photo nor a video, or not readable. */
    val refused: Int,
    /** Left out past the first [ShareIntake.MAX]. */
    val tooMany: Int,
    /** Shown in a cast; before, the share waits for the user to choose a TV. */
    val used: Boolean = false,
)

/** What a shared file is, as its own app says it. 0: not said. */
data class ShareFacts(val type: MediaType, val dateMs: Long = 0, val durationMs: Long = 0, val modified: Long = 0)

/** Looks at shared files; null for one that is neither a photo nor a video, or that does not answer in time. */
fun interface ShareReader { suspend fun read(uris: List<String>): List<ShareFacts?> }

/** Keeps the right to read the shared files (ShareHoldService). */
interface ShareHolder {
    fun hold(uris: List<String>)
    fun release()
}

/** The cast now, as far as a share is concerned. */
data class CastNow(
    /** A cast runs or starts. */
    val busy: Boolean = false,
    /** A cast of photos and videos runs: when it started, which tells it from another one. */
    val media: Long? = null,
    /** A cast of the screen runs. */
    val screen: Boolean = false,
)

/**
 * What was shared to Allcast (docs/cast-core.md §7), one share at a time, in memory only. With the process rather than a page: the cast
 * may outlive the page. A share alone starts nothing on a TV: it waits for a cast of photos and videos, the one the user
 * starts for it or the one that already runs, and its first item shows there. It ends with that cast, or when the user
 * drops it. One thread ([scope]'s).
 */
class ShareDesk(
    private val scope: CoroutineScope,
    private val reader: ShareReader,
    private val holder: ShareHolder,
    casts: Flow<CastNow>,
    private val show: (MediaItem) -> Boolean,
    /** For the technical journal: counts only. */
    private val note: (String) -> Unit = {},
    /** A share no TV shows yet is dropped: the cast that may be starting for it has nothing left to show. */
    private val abandoned: () -> Unit = {},
) {
    private val _share = MutableStateFlow<Share?>(null)
    val share: StateFlow<Share?> = _share.asStateFlow()

    private val _reading = MutableStateFlow(false)
    /** A share just came, its files are being looked at. */
    val reading: StateFlow<Boolean> = _reading.asStateFlow()

    private val _arrivals = Channel<Unit>(Channel.CONFLATED)
    /** A share came: the page to open for it. Each one told once, to whichever page is there. */
    val arrivals: Flow<Unit> = _arrivals.receiveAsFlow()

    private val _nothing = Channel<Unit>(Channel.CONFLATED)
    /** A share had nothing Allcast can show; told once. */
    val nothing: Flow<Unit> = _nothing.receiveAsFlow()

    private var now = CastNow()
    private var job: Job? = null

    init {
        scope.launch { casts.collectLatest { follow(it) } }
    }

    private suspend fun follow(n: CastNow) {
        val before = now.media
        now = n
        val s = _share.value ?: return
        when {
            n.media != null -> if (n.media != before) {
                // Held again: Android stops the service of an app long out of sight, the cast now keeps it.
                holder.hold(s.items.map { it.uri })
                // Once the cast finished to start, which is what told so.
                yield()
                showFirst()
            }
            !s.used || (n.busy && !n.screen) -> Unit
            else -> {
                // Another TV takes the photos and videos: its connection starts in the same breath.
                if (!n.busy) delay(BETWEEN_CASTS_MS)
                end(s)
            }
        }
    }

    /**
     * Another app shared [uris]; [refused] and [tooMany] are left out already. It takes the place of the share before once
     * it is known to have something to show.
     */
    fun receive(uris: List<String>, refused: Int, tooMany: Int) {
        job?.cancel()
        _arrivals.trySend(Unit)
        if (uris.isEmpty()) return nothing(refused)
        holder.hold(uris)
        _reading.value = true
        job = scope.launch {
            val facts = reader.read(uris)
            val known = uris.zip(facts).mapNotNull { (uri, f) -> f?.let { uri to it } }
            val out = refused + uris.size - known.size
            if (known.isEmpty()) return@launch nothing(out)
            _share.value = Share(known.mapIndexed { i, (uri, f) -> item(uri, f, i + 1, known.size) }, out, tooMany)
            _reading.value = false
            note("shared to Allcast: ${known.count { it.second.type == MediaType.Photo }} photo(s), ${known.count { it.second.type == MediaType.Video }} video(s), $out left out, $tooMany past the first ${ShareIntake.MAX}")
            if (now.media != null) showFirst()
        }
    }

    private fun nothing(refused: Int) {
        _reading.value = false
        note("shared to Allcast: nothing it can show, $refused left out")
        _nothing.trySend(Unit)
        when (_share.value?.used) {
            null -> holder.release()
            // It waited for this one to be read ([showFirst]).
            false -> if (now.media != null) showFirst()
            true -> Unit
        }
    }

    private fun showFirst() {
        // Another one is being read, to take its place: that one is what the user wants to see.
        if (_reading.value) return
        val first = _share.value?.items?.firstOrNull() ?: return
        if (show(first)) _share.update { it?.copy(used = true) }
    }

    /** The cast of [s] is over. What another app shared meanwhile, read or not yet, waits for the next one. */
    private fun end(s: Share) {
        if (_share.value?.items !== s.items) return
        _share.value = null
        if (!_reading.value) holder.release()
    }

    /** The user drops the share. */
    fun drop() {
        if (_share.value?.used == false) abandoned()
        job?.cancel()
        _reading.value = false
        _share.value = null
        holder.release()
    }

    /** Allcast's page is closed for good (swiped away): a share no TV shows, nor is about to, goes with it. */
    fun leave() {
        if (!now.busy || (now.screen && _share.value?.used != true)) drop()
    }

    private fun item(uri: String, f: ShareFacts, at: Int, of: Int) = MediaItem(
        id = ids.decrementAndGet(),
        type = f.type,
        title = "",
        subtitle = when {
            of == 1 -> S(if (f.type == MediaType.Photo) R.string.share_one_photo else R.string.share_one_video)
            else -> S(if (f.type == MediaType.Photo) R.string.share_photo_of else R.string.share_video_of, at, of)
        },
        durationMs = f.durationMs,
        uri = uri,
        dateMs = f.dateMs,
        modified = f.modified,
    )

    private companion object {
        /** Under zero, and never twice: MediaStore's own ids are above ([MediaItem.shared]). */
        val ids = AtomicLong(0)
        const val BETWEEN_CASTS_MS = 500L
    }
}

/**
 * What « Précédent » and « Suivant » show from [current]: a shared item's neighbours are the share's, in its order; one
 * of an earlier share is followed by the first of this one.
 */
fun mediaNeighbour(shared: List<MediaItem>, gallery: List<MediaItem>, current: MediaItem?, older: Boolean): MediaItem? {
    if (current?.shared != true) return com.allcast.ui.media.neighbour(gallery, current, older)
    val i = shared.indexOfFirst { it.same(current) }
    return if (i >= 0) shared.getOrNull(if (older) i + 1 else i - 1) else shared.firstOrNull()?.takeIf { older }
}
