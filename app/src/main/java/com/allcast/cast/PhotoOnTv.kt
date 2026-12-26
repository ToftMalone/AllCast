package com.allcast.cast

import android.graphics.Bitmap
import com.allcast.model.FrameArea
import com.allcast.model.MediaItem

/**
 * The photo on the TV, for the page that zooms in it, points at it and draws on it (ui/media/PhotoScreen.kt). In memory
 * only, gone with the photo.
 */
class PhotoOnTv(
    val item: MediaItem,
    /** The TV's frame with the whole photo in it, black around. */
    val picture: Bitmap,
    /** The photo's place in that frame. */
    val place: FrameArea,
    /** The part in sight, read again from the file with all it has; null when there is nothing more to read, or not yet. */
    val detail: PhotoDetail? = null,
    /** This phone could not draw it: the TV keeps the plain photo, and the page says so. */
    val refused: Boolean = false,
)

/** A part ([area]) of the frame in more detail than the frame's own picture. */
class PhotoDetail(val picture: Bitmap, val area: FrameArea)
