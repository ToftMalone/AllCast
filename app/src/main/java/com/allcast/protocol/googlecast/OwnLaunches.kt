package com.allcast.protocol.googlecast

import com.allcast.cast.RunningApp
import com.allcast.cast.TvInUse

/**
 * What runs on a receiver for somebody else, from its RECEIVER_STATUS: neither its idle screen, nor an app on a TV in standby, nor the mirroring app
 * that Allcast itself launched in this run (a session just ended, or a cancelled launch that came up late). In memory
 * only, a few entries.
 *
 * An app that sits there paused, or once its video ended, counts: the receiver-level status does not tell it from one
 * that plays, and asking the app itself would mean joining its session, which may end some apps when Allcast leaves it.
 */
internal class OwnLaunches(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val sessions = LinkedHashSet<String>()
    /** The receivers (their address) with a LAUNCH whose outcome is not known, and since when. */
    private val unanswered = LinkedHashMap<String, Long>()

    /** LAUNCH leaves for the receiver at [host]. */
    @Synchronized fun launching(host: String) {
        unanswered[host] = nowMs()
        while (unanswered.size > MAX) unanswered.remove(unanswered.keys.first())
    }

    /** The receiver at [host] turned the LAUNCH down: nothing of Allcast's comes up there. */
    @Synchronized fun refused(host: String) { unanswered.remove(host) }

    /** The app came up for Allcast as [sessionId]. */
    @Synchronized fun launched(host: String, sessionId: String) {
        unanswered.remove(host)
        sessions += sessionId
        while (sessions.size > MAX) sessions.remove(sessions.first())
    }

    /** The app a cast to [host] would cut off, null when none. */
    @Synchronized fun other(status: ReceiverStatus, host: String): RunningApp? {
        val late = unanswered[host]?.let { nowMs() - it <= LATE_MS } == true
        val app = status.running.firstOrNull {
            it.sessionId !in sessions && !(late && it.appId.equals(CastApps.MIRRORING, ignoreCase = true))
        } ?: return null
        return RunningApp(TvInUse.appName(app.displayName), app.appId)
    }

    private companion object {
        const val MAX = 16
        /** How long after a LAUNCH left unanswered a mirroring app that comes up is taken for Allcast's. */
        const val LATE_MS = 60_000L
    }
}
