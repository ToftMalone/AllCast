package com.allcast.discovery

import com.allcast.cast.CastJournal
import com.allcast.cast.CastJournal.Outcome
import com.allcast.cast.CastJournal.Step
import com.allcast.model.Protocol

/**
 * What the Wi-Fi Direct scan writes to the technical journal (CastJournal, memory only), so that the owner of a
 * Miracast screen that is not listed can copy why: the scans asked (not the periodic ones), why one could not run,
 * `discoverPeers` failures, and each peer seen with its WPS type, WFD role, session, port, address and whether it is
 * listed or why not. Each distinct peer state is written once per [reset] (once each time the app comes to the
 * foreground), a repeated failure or skip once until something else happens: no flooding. Main thread.
 */
class WifiDirectJournal(private val journal: () -> CastJournal?) {
    private val seen = HashSet<String>()
    private var lastProblem: String? = null

    /** The app came to the foreground: its peers are written again once. */
    fun reset() {
        seen.clear()
        lastProblem = null
    }

    /** A scan starts; [trigger]: start, refresh, wifi on (periodic scans are not written). */
    fun scan(trigger: String) {
        lastProblem = null
        write(SCAN, Outcome.Started, "scan ($trigger)")
    }

    /** No scan could run ([why]: the permission, Wi-Fi Direct unsupported). */
    fun skipped(why: String) = problem(Outcome.Ignored, "scan not run: $why")

    /** `discoverPeers` failed with WifiP2pManager's [reason]. */
    fun failed(reason: Int, retrying: Boolean) =
        problem(Outcome.Failed, "discoverPeers failed: ${reasonName(reason)}${if (retrying) ", trying again" else ""}")

    /** A peer list: each peer in a state not written yet gets its line. */
    fun peers(list: List<MiracastPeer>) {
        lastProblem = null
        for (p in list) {
            val v = Miracast.verdict(p)
            val readable = Macs.normalize(p.deviceAddress) != null
            val listed = v.listed && readable
            val why = if (v.listed && !readable) "unreadable address" else v.reason
            val detail = "${if (listed) "listed" else "not listed"} ($why); ${Miracast.describe(p)}"
            if (seen.size >= MAX_SEEN) seen.clear()
            if (seen.add(p.deviceName + '\u0000' + detail)) {
                write(p.deviceName.ifBlank { "(no name)" }, if (listed) Outcome.Ok else Outcome.Ignored, detail)
            }
        }
    }

    private fun problem(outcome: Outcome, detail: String) {
        if (detail == lastProblem) return
        lastProblem = detail
        write(SCAN, outcome, detail)
    }

    private fun write(device: String, outcome: Outcome, detail: String) =
        journal()?.record(device, Protocol.Miracast, Step.WifiDirect, outcome, detail = detail)

    companion object {
        /** The journal's device column for the scan's own lines. */
        const val SCAN = "Wi-Fi Direct"
        private const val MAX_SEEN = 500

        /** WifiP2pManager's failure codes, written out. */
        fun reasonName(reason: Int): String = when (reason) {
            0 -> "ERROR"
            1 -> "P2P_UNSUPPORTED"
            2 -> "BUSY"
            3 -> "NO_SERVICE_REQUESTS"
            else -> "reason $reason"
        }
    }
}
