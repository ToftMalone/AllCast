package com.allcast.model

enum class MediaType { Photo, Video, Audio }

/** A photo, video or song of the phone (data/MediaRepository.kt reads them from MediaStore). */
data class MediaItem(
    val id: Long,
    val type: MediaType,
    /** File name of a photo or video, title of a song. */
    val title: String,
    /** Date line of a photo or video, artist and album of a song. */
    val subtitle: String,
    val durationMs: Long = 0,
    /** content:// URI in MediaStore. */
    val uri: String? = null,
    /** When it was taken or added (epoch ms). */
    val dateMs: Long = 0,
    /** Section of the gallery it is grouped under (« Aujourd’hui », « Samedi 5 décembre », « Juillet 2026 »…). */
    val section: String = "",
)
