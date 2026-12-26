package com.allcast.cast

import java.util.concurrent.ConcurrentHashMap

/**
 * What failed with HEVC in this run, in memory only (as « what failed this run » in the protocol ranking; nothing is
 * stored, the next launch starts afresh): the phone's HEVC encoder (it would not configure, or died during a stream),
 * and each receiver that did not take an HEVC offer or stream, or dropped it soon after (by its identity in this run:
 * the Cast device key it proved, else its certificate's hash; AirPlay's device id). Either sends H.264 only from then
 * on, as before HEVC existed.
 */
object HevcMemory {
    /**
     * Whether HEVC may be sent at all (Google Cast's OFFER, AirPlay's live screen), in every quality and size. HEVC goes
     * wherever the phone has a hardware HEVC encoder (Main, CBR) for the size and rate, the receiver takes it, and nothing
     * with HEVC failed earlier in this run (below). H.264 takes over, for the rest of the run, after what the phone can
     * see: an error, invalid or late ANSWER (Cast), the encoder not starting, no first picture from the capture, the
     * receiver closing or breaking the stream before the live screen's proof (AirPlay), or the receiver dropping the
     * stream (no RTCP, the link or data connection lost) within a minute of its start (GoogleCastConnection,
     * LiveScreen: then the reconnection sends H.264).
     *
     * Not seen, hence no fallback: a receiver that takes HEVC, acknowledges its frames, and shows a black or garbled
     * picture, or holds pictures back longer than with H.264. Cast receivers acknowledge frames they receive, not frames
     * they decode, and AirPlay receivers report nothing of what they show. The technical journal says which codec went and
     * why, and for Cast what the receiver reported of the HEVC stream (frames acknowledged, key frames asked, playout
     * delay); nothing in the app forces H.264 for one TV. Off (a build that must send H.264 only), each protocol sends
     * exactly what it sent before HEVC, and the journal still says whether HEVC would have gone.
     */
    const val ENABLE = true

    /** [ENABLE]: HEVC may be offered (the protocols take it as a parameter, so that tests can turn it off). */
    val enabled: Boolean get() = ENABLE

    @Volatile private var encoder: String? = null
    private val receivers = ConcurrentHashMap<String, String>()

    fun encoderFailed(why: String) { if (encoder == null) encoder = why }

    /** Why the phone's HEVC encoder is not used any more in this run, null while it may be. */
    fun encoderFailure(): String? = encoder

    fun receiverFailed(key: String, why: String) { receivers.putIfAbsent(key, why) }

    /** Why [key]'s receiver gets H.264 only in this run, null while it may get HEVC. */
    fun receiverFailure(key: String): String? = receivers[key]

    /** What is known now, for [restore]. */
    class Snapshot internal constructor(internal val encoder: String?, internal val receivers: Set<String>)

    fun snapshot() = Snapshot(encoder, receivers.keys.toSet())

    /** Forgets what was noted since [s] (« Tester ma TV » overloads the link on purpose: cast/TvTest.kt). */
    fun restore(s: Snapshot) {
        encoder = s.encoder
        receivers.keys.retainAll(s.receivers)
    }

    /** Tests only. */
    fun clear() {
        encoder = null
        receivers.clear()
    }
}
