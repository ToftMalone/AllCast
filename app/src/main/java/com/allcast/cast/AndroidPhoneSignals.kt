package com.allcast.cast

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The phone's call, lock and heat, from Android (no extra permission):
 * - a call: AudioManager's mode (ringing, in a call, in a VoIP call), followed with addOnModeChangedListener (API 31).
 *   TelephonyCallback's call state would need READ_PHONE_STATE, a dangerous permission, and would miss VoIP calls;
 * - the lock: SCREEN_OFF, SCREEN_ON and USER_PRESENT, read against PowerManager.isInteractive and
 *   KeyguardManager.isKeyguardLocked;
 * - the heat: PowerManager.addThermalStatusListener.
 */
class AndroidPhoneSignals(private val context: Context) : PhoneSignals {
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val power get() = context.getSystemService(PowerManager::class.java)
    private val keyguard get() = context.getSystemService(KeyguardManager::class.java)

    override val inCall: Flow<Boolean> = callbackFlow {
        val am = audio
        if (am == null) {
            trySend(false)
            awaitClose {}
            return@callbackFlow
        }
        val listener = AudioManager.OnModeChangedListener { mode -> trySend(isCallMode(mode)) }
        trySend(isCallMode(am.mode))
        val ok = runCatching { am.addOnModeChangedListener(context.mainExecutor, listener) }
            .onFailure { Log.w(TAG, "mode listener", it) }.isSuccess
        awaitClose { if (ok) runCatching { am.removeOnModeChangedListener(listener) } }
    }.distinctUntilChanged()

    override val locked: Flow<Boolean> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                trySend(if (intent.action == Intent.ACTION_USER_PRESENT) false else lockedNow())
            }
        }
        trySend(lockedNow())
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // System broadcasts only: not exported (ContextCompat gives the flag its meaning on every API level).
        val ok = runCatching { ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onFailure { Log.w(TAG, "screen receiver", it) }.isSuccess
        awaitClose { if (ok) runCatching { context.unregisterReceiver(receiver) } }
    }.distinctUntilChanged()

    override fun lockedNow(): Boolean =
        power?.isInteractive == false || keyguard?.isKeyguardLocked == true

    override val thermal: Flow<Int> = callbackFlow {
        val pm = power
        if (pm == null) {
            trySend(ThermalGovernor.NONE)
            awaitClose {}
            return@callbackFlow
        }
        val listener = PowerManager.OnThermalStatusChangedListener { trySend(it) }
        trySend(pm.currentThermalStatus)
        val ok = runCatching { pm.addThermalStatusListener(context.mainExecutor, listener) }
            .onFailure { Log.w(TAG, "thermal listener", it) }.isSuccess
        awaitClose { if (ok) runCatching { pm.removeThermalStatusListener(listener) } }
    }.distinctUntilChanged()

    private companion object {
        const val TAG = "AllcastPhone"
    }
}
