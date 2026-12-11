package com.allcast.protocol.googlecast

/**
 * Logcat for the Cast client (tag `Allcast/Cast`): why a receiver said no, for hardware reports. Nothing about the
 * device is stored; JVM tests have no android.util.Log, so a missing Log is ignored.
 */
internal object CastLog {
    private const val TAG = "Allcast/Cast"

    fun w(message: String) {
        runCatching { android.util.Log.w(TAG, message) }
    }
}
