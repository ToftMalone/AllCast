package com.allcast.cast

import com.allcast.model.Device
import com.allcast.model.Protocol

/** What runs on a TV for somebody, as the TV names it; both null when it only says that something does. */
data class RunningApp(
    /** The app's name as the TV gives it (« YouTube »): shown to the user, never written to the journal. */
    val name: String? = null,
    /** Its Google Cast app id. */
    val id: String? = null,
)

/** What a TV answers when it is asked, without interrupting it, whether it is in use ([CastProtocol.inUse]). */
sealed interface TvAnswer {
    /** Nothing runs that a cast would cut off: its idle screen, or what Allcast itself left there. */
    data object Free : TvAnswer
    data class Runs(val app: RunningApp) : TvAnswer
    /** No answer in time, or a protocol that cannot tell. */
    data object Silent : TvAnswer
}

/**
 * The question on screen: something runs on [deviceName] ([app]: its name when the TV gives one); replace it? [test]: by
 * « Tester ma TV », not by a cast.
 */
data class BusyQuestion(val deviceId: String, val deviceName: String, val app: String?, val test: Boolean = false)

/**
 * Whether a cast that starts must ask first, because the TV is already playing something for somebody. The decision
 * alone, from what the TV announced and answers; [CastController] asks the TV, then the user.
 */
object TvInUse {
    sealed interface Decision {
        /** Nothing to ask. */
        data object Start : Decision
        /** The user is asked now, before anything reaches the TV. */
        data class Ask(val app: RunningApp) : Decision
        /**
         * The TV announced [app] but did not confirm it just now, and the connection itself reads what runs before it
         * takes the TV ([CastProtocol.asksBeforeTakingOver]): it decides.
         */
        data class LetConnectionAsk(val app: RunningApp) : Decision
    }

    /**
     * What each protocol of [device] announced ([com.allcast.model.Endpoint.busy]), AirPlay left out [withoutAirPlay].
     * Miracast is never there: a Wi-Fi Direct sink that takes no new session says nothing of what it shows.
     */
    fun announced(device: Device, withoutAirPlay: Boolean = false): Map<Protocol, RunningApp> = buildMap {
        for (p in listOf(Protocol.GoogleCast, Protocol.AirPlay)) {
            if (p == Protocol.AirPlay && withoutAirPlay) continue
            if (device.endpoint(p)?.busy != true) continue
            // Only Google Cast names what runs.
            put(p, RunningApp(if (p == Protocol.GoogleCast) appName(device.activity) else null))
        }
    }

    /**
     * What to do about [announced], given what the TV [answers] now. A fresh answer always wins over the announcement,
     * which may be old. Without one the announcement is the TV's last word, and stands, unless the protocol the cast
     * starts with ([asksItself], null when it does not) reads it again before it takes the TV.
     */
    fun decide(announced: Map<Protocol, RunningApp>, answers: Map<Protocol, TvAnswer>, asksItself: Protocol?): Decision {
        val running = ArrayList<RunningApp>()
        var later: RunningApp? = null
        for ((p, app) in announced) when (val a = answers[p] ?: TvAnswer.Silent) {
            TvAnswer.Free -> Unit
            is TvAnswer.Runs -> running += a.app
            TvAnswer.Silent -> if (p == asksItself) later = app else running += app
        }
        val ask = running.firstOrNull { it.name != null } ?: running.firstOrNull()
        return when {
            ask != null -> Decision.Ask(ask)
            later != null -> Decision.LetConnectionAsk(later)
            else -> Decision.Start
        }
    }

    /**
     * Whether the user, who agreed to replace [agreed], agreed to replace [now] too: the same app, or anything when
     * the TV had not said what ran.
     */
    fun covers(agreed: RunningApp, now: RunningApp): Boolean = when {
        agreed.name == null && agreed.id == null -> true
        // Android TV's own apps all share one id (Kodi, Spotify…): only their names tell them apart.
        agreed.id != null && agreed.id == now.id && now.id != NATIVE_APP -> true
        else -> agreed.name != null && agreed.name.equals(now.name, ignoreCase = true)
    }

    /**
     * The app's name out of what the TV says of itself (« Casting: Netflix » → « Netflix »); null when it says nothing.
     * On one line and [NAME_MAX] characters at most, whatever the device on the network sends.
     */
    fun appName(text: String?): String? {
        val name = text?.take(NAME_MAX * 4)?.replace(UNSEEN, " ")?.trim()?.replace(CASTING, "")?.trim()?.ifEmpty { null } ?: return null
        return if (name.length <= NAME_MAX) name else name.take(NAME_MAX - 1).trimEnd() + "…"
    }

    private const val NAME_MAX = 40

    /** Spaces, line breaks, control characters and the marks that turn a text around. */
    private val UNSEEN = Regex("[\\s\\p{Cc}\\u200E\\u200F\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069]+")

    private val CASTING = Regex("^casting\\s*:\\s*", RegexOption.IGNORE_CASE)

    /** What an Android TV gives as the id of every app of its own that plays something. */
    const val NATIVE_APP = "AndroidNativeApp"
}
