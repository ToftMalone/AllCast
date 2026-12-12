package com.allcast.protocol.airplay

import java.util.Locale
import kotlin.math.truncate

/**
 * A codec for the live screen's sound (the type-96 stream): its `ct` (compression type) and its `audioFormat` bit
 * (44.1 kHz, 16-bit stereo), as AirPlay's `supportedFormats` masks name them (doubletake `compatibility.go`).
 */
enum class ScreenAudioCodec(val ct: Int, val audioFormat: Long, val label: String) {
    /** Apple Lossless, sent as uncompressed (verbatim) frames: [AlacVerbatim]. */
    Alac(2, 0x40000, "ALAC"),
    /** Linear PCM, 16-bit big-endian samples (RAOP's L16): for a receiver that lists PCM and not ALAC. */
    Pcm(1, 0x800, "PCM"),
}

/**
 * How the live screen's sound is set up for a receiver: the codec ([choose]) and the receiver's volume for the new
 * stream ([initialVolume]).
 */
object ScreenAudioPolicy {
    const val PCM_MASK = 0x800L
    const val ALAC_MASK = 0x40000L
    const val AAC_LC_MASK = 0x400000L
    const val AAC_ELD_MASK = 0x1000000L

    /** The codec picked, the mask it was picked from, where that mask came from, and a warning for the journal. */
    data class Choice(val codec: ScreenAudioCodec, val mask: Long?, val source: String, val warning: String? = null) {
        fun describe(): String = buildString {
            append("${codec.label} (ct ${codec.ct}, audioFormat 0x${java.lang.Long.toHexString(codec.audioFormat)})")
            append(
                if (mask == null) ", the receiver lists no screen audio formats"
                else ", receiver's formats 0x${java.lang.Long.toHexString(mask)} ($source: ${names(mask)})",
            )
            warning?.let { append("; $it") }
        }
    }

    /**
     * The codec for [screenStream] (`info.supportedFormats.screenStream` of the control SETUP answer), or when the
     * receiver did not give it, the formats its [features] bits 18 to 21 advertise (doubletake
     * `effectiveSupportedFormats`). ALAC whenever it is listed, or nothing is (doubletake `screenAudioCodec`: its test
     * profiles of real CoreUtils TVs, LG and Roku, all list ALAC); PCM when only it is; a receiver that lists only
     * AAC (AAC-ELD, which Apple's senders prefer, or AAC-LC) gets ALAC with a warning: Allcast has no AAC-ELD encoder
     * for this stream.
     */
    fun choose(screenStream: Long?, features: Long): Choice {
        val (mask, source) = when {
            screenStream != null -> screenStream to "supportedFormats.screenStream"
            else -> {
                var m = 0L
                if (features and (1L shl 18) != 0L) m = m or PCM_MASK
                if (features and (1L shl 19) != 0L) m = m or ALAC_MASK
                if (features and (1L shl 20) != 0L) m = m or AAC_LC_MASK
                if (features and (1L shl 21) != 0L) m = m or AAC_ELD_MASK
                (if (m == 0L) null else m) to "feature bits 18-21"
            }
        }
        return when {
            mask == null || mask == 0L -> Choice(ScreenAudioCodec.Alac, mask, source)
            mask and ALAC_MASK != 0L -> Choice(ScreenAudioCodec.Alac, mask, source)
            mask and PCM_MASK != 0L -> Choice(ScreenAudioCodec.Pcm, mask, source)
            else -> Choice(
                ScreenAudioCodec.Alac, mask, source,
                "ALAC is not listed and Allcast has no encoder for what is: ALAC sent anyway, the TV may stay silent",
            )
        }
    }

    private fun names(mask: Long): String = listOfNotNull(
        "PCM".takeIf { mask and PCM_MASK != 0L },
        "ALAC".takeIf { mask and ALAC_MASK != 0L },
        "AAC-LC".takeIf { mask and AAC_LC_MASK != 0L },
        "AAC-ELD".takeIf { mask and AAC_ELD_MASK != 0L },
    ).ifEmpty { listOf("none known") }.joinToString(", ")

    const val DEFAULT_DB = -20.0
    const val QUIET_DB = -27.0
    const val MUTED_DB = -144.0
    const val MIN_DB = -30.0

    /**
     * The volume (dB) sent with `SET_PARAMETER` right after RECORD, whatever the receiver reported ([reported]: its
     * `initialVolume`, else what `GET_PARAMETER volume` answered; null when neither): a saved receiver volume does not
     * set a new stream's gain (doubletake commit 7972cd2), so it is always sent, as Apple's senders do for receivers
     * they cannot classify. The value follows Apple's policy as doubletake reads it (`applyInitialVolumeHeuristics`):
     * unknown or invalid → −20 dB; on a TV built on a third-party receiver ([thirdPartyTv]: feature 49 with 26 or 51)
     * that is the only correction, else 0 dB or more → −20 dB and −30 dB or less → −27 dB. One departure: the mute
     * value, −144 dB, becomes −20 dB (the cast was started to carry the sound). With why, for the journal.
     */
    fun initialVolume(reported: Double?, thirdPartyTv: Boolean): Pair<Double, String> {
        if (reported == null || reported.isNaN() || reported.isInfinite()) return DEFAULT_DB to "volume unknown"
        if (reported == MUTED_DB) return DEFAULT_DB to "receiver muted (−144 dB)"
        if (reported > 0 || reported < MUTED_DB) return DEFAULT_DB to "invalid volume $reported dB"
        val whole = truncate(reported)
        return when {
            thirdPartyTv -> reported to "kept"
            whole >= 0 -> DEFAULT_DB to "0 dB or more (Apple's « loud »)"
            whole <= MIN_DB -> QUIET_DB to "−30 dB or less (Apple's « quiet »)"
            else -> reported to "kept"
        }
    }

    /** A TV on a third-party AirPlay receiver as Apple's senders classify it: feature 49 with 26 or 51. */
    fun thirdPartyTv(features: Long): Boolean =
        features and (1L shl 49) != 0L && (features and (1L shl 26) != 0L || features and (1L shl 51) != 0L)

    /** The `volume: X` line of a `GET_PARAMETER` answer, null when there is none (doubletake `parseReceiverVolume`). */
    fun parseVolume(body: String): Double? = body.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.substringBefore(':', "").trim().equals("volume", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.toDoubleOrNull()?.takeIf { !it.isNaN() && !it.isInfinite() }

    /** The `SET_PARAMETER` body (text/parameters). */
    fun volumeBody(db: Double): String = String.format(Locale.ROOT, "volume: %.6f\r\n", db)
}
