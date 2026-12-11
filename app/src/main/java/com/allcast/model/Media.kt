package com.allcast.model

enum class MediaType { Photo, Video, Audio }

/** A photo, video or song of the phone. */
data class MediaItem(
    val id: Long,
    val type: MediaType,
    val title: String,
    /** Album, artist or date line. */
    val subtitle: String,
    val durationMs: Long = 0,
    /** content:// URI, or null for the demo items drawn from [palette]. */
    val uri: String? = null,
    /** Two colours of the demo thumbnail. */
    val palette: Pair<Long, Long> = 0xFF8EA7C9 to 0xFF5B6F9A,
    /** Section of the gallery (« Aujourd’hui », « Cette semaine »…). */
    val section: String = "",
)
