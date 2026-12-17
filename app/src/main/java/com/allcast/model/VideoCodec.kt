package com.allcast.model

/**
 * The video codec of a stream the capture makes. H.264 is what every receiver takes; HEVC (H.265), in every quality
 * and size, wherever the phone has a hardware HEVC encoder for the size and rate and the receiver takes it (Google
 * Cast: its ANSWER chose the HEVC stream of the OFFER; AirPlay: features bit 42), unless HEVC failed with that
 * receiver or encoder earlier in this run. Nothing about it is stored: chosen again at each cast.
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
