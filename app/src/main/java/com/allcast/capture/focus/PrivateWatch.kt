package com.allcast.capture.focus

/**
 * Whether a private app (Settings › « Private apps ») is in sight during a whole-screen cast, from the apps in sight
 * ([ForegroundTracker]): [State.inFront] names it at once, and goes at once once none is in sight (the phone's texts
 * stop naming it); [State.cardOn], the TV's card, stays [releaseMs] longer, so that the session page (mirrored) and the
 * notification drop the name before the TV shows the phone again, and so that the first instant of the recent apps
 * screen stays hidden. A private app back within [releaseMs] keeps the card without a gap. Allcast itself is never
 * private. Pure: used on the capture's thread.
 */
class PrivateWatch(private val ownPackage: String, private val releaseMs: Long = 500) {
    data class State(val inFront: String?, val cardOn: Boolean)

    private var leftAt = Long.MIN_VALUE
    private var wasIn = false
    private var last = State(null, false)

    /**
     * The state now, [visible] being the packages in sight (the one in front first when [front] is given) and
     * [privateSet] the private apps.
     */
    fun update(visible: Set<String>, privateSet: Set<String>, nowMs: Long, front: String? = null): State =
        compute(visible, privateSet, nowMs, front).also { last = it }

    /**
     * The apps in sight could not be read (usage access granted, the events not readable): the last state stands, so a
     * private app's card stays on (fails closed) until a read says otherwise.
     */
    fun unread(): State = last

    private fun compute(visible: Set<String>, privateSet: Set<String>, nowMs: Long, front: String?): State {
        val candidates = visible.filter { it != ownPackage && it in privateSet }
        val inFront = if (front != null && front in candidates) front else candidates.minOrNull()
        if (inFront != null) {
            wasIn = true
            return State(inFront, true)
        }
        if (wasIn) {
            wasIn = false
            leftAt = nowMs
        }
        val cardOn = leftAt != Long.MIN_VALUE && nowMs - leftAt < releaseMs
        if (!cardOn) leftAt = Long.MIN_VALUE
        return State(null, cardOn)
    }

    fun reset() {
        wasIn = false
        leftAt = Long.MIN_VALUE
        last = State(null, false)
    }
}
