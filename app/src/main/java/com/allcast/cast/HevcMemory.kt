package com.allcast.cast

import java.util.concurrent.ConcurrentHashMap

/**
 * What failed with HEVC in this run, in memory only (as « what failed this run » in the protocol ranking; nothing is
 * stored, the next launch starts afresh): the phone's HEVC encoder (it would not configure, or died during a stream),
 * and each receiver that did not take an HEVC offer or stream (by its identity in this run: the Cast certificate's
 * hash, AirPlay's device id). Either sends H.264 only from then on, as before HEVC existed.
 */
object HevcMemory {
    /**
     * Whether HEVC may be sent at all (Google Cast's OFFER, AirPlay's live screen). False in this build: HEVC has never
     * met a real receiver, and the fallbacks to H.264 only catch what the phone can see (an error, an invalid or late
     * ANSWER, the encoder not starting, no first picture, the receiver dropping the stream). A TV that takes the stream
     * but decodes it badly or slowly (a black or garbled picture; more delay, since the HEVC SPS goes as the encoder made
     * it and `sps_max_num_reorder_pics > 0` can make a decoder hold pictures back) would count as a success, and nothing
     * would switch back. While off, « Max » sends the H.264-only OFFER and live screen exactly as before HEVC, and the
     * technical journal still says whether HEVC would have been offered and why (« switched off in this build »).
     *
     * Turn it on once a cast in « Max » to the Freebox Player Pop (and to the Philips, if it advertises features bit 42)
     * shows a good picture with the same delay as H.264. Then help_protocol_2 may again say « …, just as a TV that
     * could not take HEVC gets H.264 until then. » (FR: « …, comme une TV qui n’a pas pris le HEVC reçoit du H.264. »).
     */
    const val ENABLE = false

    /** Tests only: the HEVC paths run as if [ENABLE] were on (reset by [clear]). */
    @Volatile var enabledForTests = false

    /** [ENABLE], or a test that drives the HEVC paths. */
    val enabled: Boolean get() = ENABLE || enabledForTests

    @Volatile private var encoder: String? = null
    private val receivers = ConcurrentHashMap<String, String>()

    fun encoderFailed(why: String) { if (encoder == null) encoder = why }

    /** Why the phone's HEVC encoder is not used any more in this run, null while it may be. */
    fun encoderFailure(): String? = encoder

    fun receiverFailed(key: String, why: String) { receivers.putIfAbsent(key, why) }

    /** Why [key]'s receiver gets H.264 only in this run, null while it may get HEVC. */
    fun receiverFailure(key: String): String? = receivers[key]

    /** Tests only. */
    fun clear() {
        encoder = null
        receivers.clear()
        enabledForTests = false
    }
}
