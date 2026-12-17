package com.allcast.model

/**
 * The video codec of a stream the capture makes. H.264 is what every receiver takes and what Allcast sends by
 * default; HEVC (H.265) only where the phone has a hardware HEVC encoder for the size and rate, and the receiver took
 * it (Google Cast: its ANSWER chose the HEVC stream of the OFFER; AirPlay: features bit 42 and a display above 1080
 * lines). Nothing about it is stored: chosen again at each cast.
 */
enum class VideoCodec {
    H264,
    Hevc,
    ;

    /** As the technical journal names it. */
    val label: String get() = when (this) {
        H264 -> "H.264"
        Hevc -> "HEVC"
    }
}
