package com.allcast.ui.media

import com.allcast.data.MediaAccess
import com.allcast.model.MEDIA_ORDER
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType

/** « Tout », « Photos », « Vidéos »: what the gallery shows, and what « Précédent » and « Suivant » go through. */
enum class GalleryFilter {
    All, Photos, Videos;

    fun takes(type: MediaType) = when (this) {
        All -> true
        Photos -> type == MediaType.Photo
        Videos -> type == MediaType.Video
    }
}

/** The phone's gallery as Allcast may read it now. In memory only, read again each time its page comes to the front. */
data class GalleryState(
    /** [photos] and [videos] were asked of Android: before, nothing says they are refused. */
    val checked: Boolean = false,
    /** Read at least once: before, nothing says the gallery is empty. */
    val loaded: Boolean = false,
    val photos: MediaAccess = MediaAccess.None,
    val videos: MediaAccess = MediaAccess.None,
    /** Newest first ([MEDIA_ORDER]). */
    val items: List<MediaItem> = emptyList(),
) {
    /** Some of what [filter] shows may be read, if only the items the user picked. */
    fun mayRead(filter: GalleryFilter): Boolean =
        (filter.takes(MediaType.Photo) && photos != MediaAccess.None) || (filter.takes(MediaType.Video) && videos != MediaAccess.None)

    fun shown(filter: GalleryFilter): List<MediaItem> = if (filter == GalleryFilter.All) items else items.filter { filter.takes(it.type) }
}

/**
 * The item after [current] in [items] (the gallery's order): the older one for [older] (« Suivant », the next tile), the
 * newer one otherwise; null at the end. [current] may not be in the list (deleted since, or of the kind the filter
 * hides): its place in the order counts then.
 */
fun neighbour(items: List<MediaItem>, current: MediaItem?, older: Boolean): MediaItem? {
    if (current == null) return null
    val i = items.indexOfFirst { it.same(current) }
    return when {
        i >= 0 -> items.getOrNull(if (older) i + 1 else i - 1)
        older -> items.firstOrNull { MEDIA_ORDER.compare(it, current) > 0 }
        else -> items.lastOrNull { MEDIA_ORDER.compare(it, current) < 0 }
    }
}

/** What the grid is made of, in order: one entry per cell or full-width line, so that an item's place is its index. */
sealed interface GalleryEntry {
    /** What Allcast may not see, with the way to change it. */
    data class Access(val limit: AccessLimit) : GalleryEntry
    data class Header(val title: String, val count: Int) : GalleryEntry
    data class Tile(val item: MediaItem) : GalleryEntry

    /** « Seules les photos et vidéos enregistrées sur ce téléphone… ». */
    data object OnlyPhone : GalleryEntry
}

/** What [GalleryState] leaves out of what the filter asks for. */
enum class AccessLimit { Partial, NoPhotos, NoVideos }

fun accessLimit(state: GalleryState, filter: GalleryFilter): AccessLimit? {
    val photos = filter.takes(MediaType.Photo)
    val videos = filter.takes(MediaType.Video)
    return when {
        (photos && state.photos == MediaAccess.Partial) || (videos && state.videos == MediaAccess.Partial) -> AccessLimit.Partial
        photos && state.photos == MediaAccess.None -> AccessLimit.NoPhotos
        videos && state.videos == MediaAccess.None -> AccessLimit.NoVideos
        else -> null
    }
}

fun galleryEntries(items: List<MediaItem>, limit: AccessLimit?): List<GalleryEntry> = buildList {
    limit?.let { add(GalleryEntry.Access(it)) }
    items.groupBy { it.section }.forEach { (title, list) ->
        add(GalleryEntry.Header(title, list.size))
        list.forEach { add(GalleryEntry.Tile(it)) }
    }
    add(GalleryEntry.OnlyPhone)
}

/** The index of [item]'s tile, -1 when it is not shown. */
fun List<GalleryEntry>.indexOf(item: MediaItem?): Int =
    if (item == null) -1 else indexOfFirst { it is GalleryEntry.Tile && it.item.same(item) }

/** The section the entry at [index] is under, for the scroll handle's label. */
fun List<GalleryEntry>.sectionAt(index: Int): String? {
    for (i in index.coerceIn(-1, lastIndex) downTo 0) (this[i] as? GalleryEntry.Header)?.let { return it.title }
    return (firstOrNull { it is GalleryEntry.Header } as? GalleryEntry.Header)?.title
}

/** What stands in for the grid while what the filter shows may not be read. */
enum class AccessStep {
    /** Something may be read: the grid shows. */
    Open,

    /** Android's dialog is up (or about to be): nothing says « refused » behind it. */
    Pending,

    /** Not granted, and Android still asks: the « Autoriser l’accès » button. */
    Ask,

    /** Android no longer asks: the way is its settings. */
    Refused,
}

fun accessStep(state: GalleryState, filter: GalleryFilter, pending: Boolean, refusedForGood: Boolean): AccessStep = when {
    state.mayRead(filter) -> AccessStep.Open
    pending || !state.checked -> AccessStep.Pending
    refusedForGood -> AccessStep.Refused
    else -> AccessStep.Ask
}

/** Android is asked without a tap once in the app's life, when the page first opens; afterwards only the button asks. */
fun asksAtOnce(askedBefore: Boolean, state: GalleryState): Boolean =
    !askedBefore && state.photos == MediaAccess.None && state.videos == MediaAccess.None

/**
 * After a request that came back refused: whether Android has stopped asking. It then has no rationale to show, but so
 * it is while its dialog was only ever closed, never refused. Refused once, it has one: a rationale before the request,
 * or in an earlier run ([refusedOnce]), and none after it is a refusal for good. So is an answer that came at once
 * ([tookMs]): no dialog showed (refused in Android's settings, or by the phone's administrator).
 */
fun refusedForGood(refusedOnce: Boolean, rationaleBefore: Boolean, rationaleAfter: Boolean, tookMs: Long): Boolean =
    !rationaleAfter && (refusedOnce || rationaleBefore || tookMs < NO_DIALOG_MS)

/** Nobody sees Android's dialog come up and closes it in less. */
private const val NO_DIALOG_MS = 300L

/** Where a photo or video is, on its tile and in the bar. */
enum class ItemState {
    None, Loading, Sent, OnTv,

    /** Chosen, but the TV shows the « En pause » card over it. */
    Paused,
}

/**
 * [delayed]: a delayed stream still has the last choice under way. While the TV is [lost], nothing is said to be on it, nor while
 * a pause's card is ([paused]).
 */
fun MediaOnTv?.stateOf(item: MediaItem, delayed: Boolean, lost: Boolean, paused: Boolean = false): ItemState = when {
    this == null || lost -> ItemState.None
    item.same(loading) -> ItemState.Loading
    !item.same(this.item) -> ItemState.None
    paused -> ItemState.Paused
    delayed -> ItemState.Sent
    else -> ItemState.OnTv
}
