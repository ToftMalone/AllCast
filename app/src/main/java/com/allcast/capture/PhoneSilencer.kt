package com.allcast.capture

import android.content.Context
import android.media.AudioManager
import android.util.Log

/** The phone's media volume (Android's STREAM_MUSIC), behind an interface so that [VolumeKeeper] runs in JVM tests. */
interface MediaVolume {
    /** The device does not let apps change it (a fixed-volume device). */
    val fixed: Boolean
    fun index(): Int
    fun muted(): Boolean
    /** The lowest index that is not silent (at least 1). */
    fun lowestAudible(): Int
    fun mute()
    fun unmute()
    fun set(index: Int)
    /** What may keep Allcast from changing it (Do Not Disturb, an app-op), for the journal; null when nothing known. */
    fun blocked(): String? = null
}

/** How Allcast keeps the phone quiet: muted, or at its lowest step when muting also silences the playback capture. */
enum class PhoneQuiet { Muted, Lowest }

/** What the volume was before Allcast touched it, and how it was made quiet. */
data class SavedVolume(val index: Int, val muted: Boolean, val mode: PhoneQuiet)

/** Where [SavedVolume] is kept: preferences, so that a process that dies cannot leave the phone muted. */
interface SavedVolumeStore {
    fun load(): SavedVolume?
    fun save(v: SavedVolume)
    fun clear()
}

/**
 * « Le téléphone reste silencieux », for the whole process: the phone's media volume is muted (or set to its lowest
 * step, [PhoneQuiet.Lowest]) while at least one capture sends its sound to a TV ([hold]), and given back when the last
 * one lets go ([release]). The volume as it was is saved before the first change, in [store], so that a crash cannot
 * leave the phone muted: [restoreSaved] runs at the next start.
 *
 * Holders are counted: a capture that replaces another one never has the old one's late release unmute it.
 * Restoring gives back only what Allcast changed: a volume the user changed during the cast is left as it is.
 */
class VolumeKeeper(private val volume: MediaVolume, private val store: SavedVolumeStore) {
    private val holders = LinkedHashSet<Any>()

    /** The device does not let apps change its media volume. */
    val fixed: Boolean get() = volume.fixed

    /** The result of [hold]: whether the phone is quiet now, and a line for the technical journal. */
    data class Outcome(val quiet: Boolean, val detail: String)

    /** Makes the phone quiet for [owner], by [mode] (again with another mode: the new one applies). */
    @Synchronized
    fun hold(owner: Any, mode: PhoneQuiet): Outcome {
        if (volume.fixed) return Outcome(false, "the phone's volume is fixed: it cannot be silenced")
        val before = state()
        val saved = store.load()
        if (saved == null) store.save(SavedVolume(volume.index(), volume.muted(), mode))
        else if (saved.mode != mode) store.save(saved.copy(mode = mode))
        holders += owner
        val original = store.load() ?: SavedVolume(volume.index(), volume.muted(), mode)
        runCatching {
            when (mode) {
                PhoneQuiet.Muted -> if (!volume.muted()) volume.mute()
                PhoneQuiet.Lowest -> {
                    // Already silent before Allcast (muted or at 0): nothing to lower.
                    if (!original.muted && original.index > 0) {
                        // Lowered first, so that unmuting never plays a moment at the old volume.
                        volume.set(volume.lowestAudible())
                        if (volume.muted()) volume.unmute()
                    }
                }
            }
        }.onFailure { return Outcome(quiet(), "phone volume: ${it.javaClass.simpleName} ${it.message ?: ""} (was $before)${volume.blocked()?.let { b -> "; $b" } ?: ""}") }
        val quiet = quiet()
        val how = if (mode == PhoneQuiet.Muted) "muted" else "set to its lowest step (${volume.lowestAudible()})"
        return Outcome(
            quiet,
            if (quiet) "phone media volume $how (was $before)"
            else "phone media volume could not be $how: Android left it at ${state()} (was $before); ${volume.blocked() ?: "no reason given (Do Not Disturb off, volume not fixed)"}",
        )
    }

    /** [owner] lets go; the last one gives the volume back: what was done, null when nothing was. */
    @Synchronized
    fun release(owner: Any): String? {
        if (!holders.remove(owner) || holders.isNotEmpty()) return null
        return restore()
    }

    /** At start: a volume saved by a process that died is given back, unless a capture holds it. */
    @Synchronized
    fun restoreSaved(): String? = if (holders.isEmpty()) restore() else null

    /**
     * The process is going (a crash, the mirroring service destroyed): the volume is given back now, whoever still
     * holds it, rather than at the next start. What was done, null when nothing was.
     */
    @Synchronized
    fun restoreNow(): String? {
        holders.clear()
        return restore()
    }

    /** Whether someone holds the phone quiet. */
    @Synchronized
    fun held(): Boolean = holders.isNotEmpty()

    /** Whether the phone's media sound is off now, as the current hold made it ([PhoneQuiet.Lowest]: at that step). */
    @Synchronized
    fun quiet(): Boolean {
        if (volume.muted() || volume.index() == 0) return true
        val mode = store.load()?.mode ?: return false
        return mode == PhoneQuiet.Lowest && volume.index() <= volume.lowestAudible()
    }

    private fun restore(): String? {
        val saved = store.load() ?: return null
        val before = state()
        runCatching {
            when (saved.mode) {
                PhoneQuiet.Muted -> {
                    // Still muted as Allcast left it: unmute (Android gives the index back); a mute from before stays.
                    if (!saved.muted && volume.muted()) volume.unmute()
                    if (!saved.muted && volume.index() == 0 && saved.index > 0) volume.set(saved.index)
                }
                PhoneQuiet.Lowest -> {
                    if (volume.index() == volume.lowestAudible() && saved.index != volume.index()) volume.set(saved.index)
                    if (saved.muted && !volume.muted()) volume.mute()
                }
            }
        }.onFailure { Log.w(TAG, "restore", it) }
        store.clear()
        return "phone media volume given back: ${state()} (was $before; before the cast ${describe(saved.index, saved.muted)})"
    }

    private fun state() = describe(volume.index(), volume.muted())

    private fun describe(index: Int, muted: Boolean) = if (muted) "muted ($index)" else "$index"

    private companion object {
        const val TAG = "AllcastSilencer"
    }
}

/** The Android side of [VolumeKeeper]: STREAM_MUSIC through AudioManager, the saved volume in preferences. */
object PhoneSilencer {
    private const val PREFS = "allcast_phone_volume"
    private const val KEY_VOLUME = "volume"
    private const val KEY_MUTED = "muted"
    private const val KEY_MODE = "mode"

    @Volatile private var keeper: VolumeKeeper? = null

    /** The process's one keeper. */
    fun keeper(context: Context): VolumeKeeper = keeper ?: synchronized(this) {
        keeper ?: create(context.applicationContext).also { keeper = it }
    }

    /** At start: a volume saved by a session that never ended (the process died) is given back. */
    fun restoreAfterCrash(context: Context) {
        keeper(context).restoreSaved()?.let { Log.i("AllcastSilencer", it) }
    }

    /**
     * The process is going (an uncaught exception, the mirroring service destroyed): the volume is given back at once,
     * synchronously. Only this process's keeper: one never made here muted nothing.
     */
    fun restoreNow() {
        keeper?.restoreNow()?.let { Log.i("AllcastSilencer", it) }
    }

    /** Why Android may refuse Allcast's change of the media volume, plainly; null when nothing is known to stop it. */
    private fun blockedReason(context: Context, am: AudioManager?): String? {
        val why = ArrayList<String>()
        if (am == null) return "no AudioManager"
        if (am.isVolumeFixed) why += "this phone's volume is fixed"
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        when (nm?.currentInterruptionFilter) {
            android.app.NotificationManager.INTERRUPTION_FILTER_NONE -> why += "Do Not Disturb is on (total silence)"
            android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS -> why += "Do Not Disturb is on (alarms only)"
            android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY -> why += "Do Not Disturb is on (priority only)"
            else -> Unit
        }
        runCatching {
            val ops = context.getSystemService(android.app.AppOpsManager::class.java)
            val mode = ops?.checkOpNoThrow("android:audio_media_volume", android.os.Process.myUid(), context.packageName)
            if (mode != null && mode != android.app.AppOpsManager.MODE_ALLOWED && mode != android.app.AppOpsManager.MODE_DEFAULT) {
                why += "the app-op AUDIO_MEDIA_VOLUME is not allowed for Allcast (mode $mode)"
            }
        }
        return if (why.isEmpty()) null else why.joinToString("; ")
    }

    private fun create(context: Context): VolumeKeeper {
        val am = context.getSystemService(AudioManager::class.java)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stream = AudioManager.STREAM_MUSIC
        val volume = object : MediaVolume {
            override val fixed: Boolean get() = am == null || am.isVolumeFixed
            override fun index(): Int = am?.getStreamVolume(stream) ?: 0
            override fun muted(): Boolean = am?.isStreamMute(stream) ?: false
            override fun lowestAudible(): Int = maxOf(1, am?.getStreamMinVolume(stream) ?: 0)
            override fun mute() { am?.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0) }
            override fun unmute() { am?.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) }
            override fun set(index: Int) { am?.setStreamVolume(stream, index, 0) }
            override fun blocked(): String? = blockedReason(context, am)
        }
        val store = object : SavedVolumeStore {
            override fun load(): SavedVolume? {
                if (!prefs.contains(KEY_VOLUME)) return null
                val mode = runCatching { PhoneQuiet.valueOf(prefs.getString(KEY_MODE, null) ?: "Muted") }.getOrDefault(PhoneQuiet.Muted)
                return SavedVolume(prefs.getInt(KEY_VOLUME, 0), prefs.getBoolean(KEY_MUTED, false), mode)
            }
            // Written at once (commit): the process may die right after muting.
            override fun save(v: SavedVolume) {
                prefs.edit().putInt(KEY_VOLUME, v.index).putBoolean(KEY_MUTED, v.muted).putString(KEY_MODE, v.mode.name).commit()
            }
            override fun clear() { prefs.edit().clear().commit() }
        }
        return VolumeKeeper(volume, store)
    }
}
