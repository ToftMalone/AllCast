package com.allcast.model

enum class MediaType { Photo, Video }

/** A photo or video of the phone, as the gallery lists it. Its [title] and [uri] never go to the journal or the logs. */
data class MediaItem(
    val id: Long,
    val type: MediaType,
    /** The file's name. */
    val title: String,
    /** Its date line. */
    val subtitle: String,
    val durationMs: Long = 0,
    /** content:// URI in MediaStore. */
    val uri: String,
    /** When it was taken or added (epoch ms). */
    val dateMs: Long = 0,
    /** The section of the gallery it is grouped under (« Aujourd’hui », « Juillet 2026 »…). */
    val section: String = "",
    /** When its file last changed (as MediaStore says, 0 unknown): a photo rotated or cropped in place is another picture. */
    val modified: Long = 0,
) {
    /** From another app's « Partager » (share/ShareDesk.kt), whose ids are under zero: never the same as one of the gallery. */
    val shared: Boolean get() = id < 0

    /** The same photo or video, whatever the gallery's texts say of it now (a reload, another day). */
    fun same(other: MediaItem?): Boolean = other != null && id == other.id && type == other.type

    /** [same], and its file did not change in between. */
    fun sameFile(other: MediaItem?): Boolean = same(other) && modified == other?.modified
}

/**
 * The order of the gallery, newest first: the grid, « Précédent » (the newer one) and « Suivant » (the older one). Total,
 * so that an item deleted since still has its place in it.
 */
val MEDIA_ORDER: Comparator<MediaItem> =
    compareByDescending<MediaItem> { it.dateMs }.thenByDescending { it.id }.thenBy { it.type }

/** Why a chosen photo or video did not go to the TV. */
enum class MediaFailure {
    /** No longer on the phone, or Allcast may no longer read it. */
    Gone,

    /** The file cannot be read (damaged, cut short, an unknown image format). */
    Unreadable,

    /** A video this phone cannot play (no decoder for it, protected). */
    NotSupported,
}

/** What the TV shows in a cast of photos and videos (ScreenSource.Media). Amnesic: in memory, gone with the cast. */
data class MediaOnTv(
    /** The picture on the TV now (a video's last picture included); null: the « Choosing a photo » card. */
    val item: MediaItem? = null,
    /** Chosen, not on the TV yet. */
    val loading: MediaItem? = null,
    /** The last choice, when it failed; the next choice clears it. The TV kept what it showed. */
    val failure: Failed? = null,
    /** The video's state, when [item] is one. */
    val playback: VideoPlayback? = null,
    /** The video was playing and waits for the cast (a pause, a lost TV, a call): it plays again on its own after it. */
    val waiting: Boolean = false,
    /** A call rings or runs on the phone: a video that is [waiting] waits for it. */
    val inCall: Boolean = false,
) {
    /** [serial]: two identical failures in a row are two values. */
    data class Failed(val item: MediaItem, val why: MediaFailure, val serial: Int)

    /** The last item asked for: what « Previous » and « Next » start from, so that an unreadable item is passed over. */
    val asked: MediaItem? get() = loading ?: failure?.item ?: item
}

data class VideoPlayback(
    val playing: Boolean,
    val ended: Boolean = false,
    /** The position, and the elapsedRealtime it was read at ([position] works out the one now). */
    val positionMs: Long,
    val at: Long,
    /** 0 when the file does not say. */
    val durationMs: Long,
    val hasSound: Boolean,
    /** Meant to play, and still while its picture is looked for (it starts, or was moved): soon on its way. */
    val seeking: Boolean = false,
    /** An HDR video this phone's decoder does not convert: its colours look pale on the TV. */
    val hdrNotConverted: Boolean = false,
) {
    /** The position at [now] (elapsedRealtime). */
    fun position(now: Long): Long {
        val p = (if (playing && !seeking) positionMs + (now - at) else positionMs).coerceAtLeast(0)
        return if (durationMs > 0) minOf(p, durationMs) else p
    }
}
