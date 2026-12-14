package com.allcast.cast

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Device
import com.allcast.model.PrivateGuard
import com.allcast.model.ScreenSource
import com.allcast.model.TvCard
import com.allcast.stream.HttpLease
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/** The user's MediaProjection consent (the result of createScreenCaptureIntent). [data] is null only in tests. */
class ProjectionGrant(val resultCode: Int, val data: Intent?)

/** The screen capture running for a session (capture/ScreenCapture.kt), as the controller drives it. */
interface CaptureHandle : MirrorSource {
    /** A small copy of what is sent, for the session page; null until the first frame. */
    val preview: StateFlow<Bitmap?>

    /** The picture has been black for a while: protected content (FLAG_SECURE, DRM) is on screen. */
    val protectedContent: StateFlow<Boolean>

    /** Set when the capture stopped on its own (the system revoked the projection, the screen locked, an encoder died). */
    val ended: StateFlow<CastError?>

    /** What the capture did on its own (a gallery's photo shown fullscreen…), one line each, for the technical journal. */
    val notes: kotlinx.coroutines.flow.Flow<String> get() = kotlinx.coroutines.flow.emptyFlow()

    /** Whether a protocol carries the phone's sound to the TV now; null when the capture does not say. */
    val soundCarried: StateFlow<Boolean>? get() = null

    /**
     * Single app (Android 14+): the shared app is out of sight (another app in front, the home screen), so it draws
     * nothing for the TV; null when the capture does not say. The controller holds it as a pause (PauseReason.Hidden).
     */
    val contentHidden: StateFlow<Boolean>? get() = null

    /**
     * Stops sending new pictures of the screen (the sound is silenced), or starts again. With a card ([showCard]) the
     * card goes first and stands for the screen; without one the encoder repeats the last picture.
     */
    fun setPaused(paused: Boolean)

    /**
     * While paused or lost, encodes nothing at all ([idle]) rather than repeats and silence: the TV is gone or too hot,
     * or its protocol takes nothing while paused (ConnectionCapabilities.framesWhilePaused). The video encoder is
     * suspended, the sound is not encoded; lifted, the next picture is a key frame. Told before [setPaused] (false).
     * With a card, set only once the card's key frame went ([showCard]), so that the TV keeps the card.
     */
    fun setIdle(idle: Boolean) {}

    /** Whether this capture can show a card on the TV instead of the screen ([showCard]); false until it runs. */
    val cardsOnTv: Boolean get() = false

    /**
     * Shows [card] instead of the screen (null: the screen again, at once). Returns the card's key frame time (µs, the
     * encoder's output time) once it is encoded, or null: no relay, an idle encoder, or a second passed. A private app
     * in sight ([privateApp]) keeps the Private card whatever is asked here.
     */
    suspend fun showCard(card: TvCard?): Long? = null

    /** The private app in sight during a whole-screen cast (its label, never shown on the TV), null when none. */
    val privateApp: StateFlow<String?>? get() = null

    /**
     * Whether the TV is hidden for a private app now: true as soon as one is in sight, false only once the screen is
     * back on the TV (a little after [privateApp] went null). The cast holds its Private pause for exactly this long,
     * so that a pause still holding afterwards gets its own card only once the Private card is gone.
     */
    val privateHidden: StateFlow<Boolean>? get() = null

    /** Whether the private apps are watched, and why not; null when the capture does not say. */
    val privateGuard: StateFlow<PrivateGuard>? get() = null

    /**
     * A view of this capture for one TV ([name]: its device id): its own bus (the shared pictures, its own sound form,
     * its own backpressure), its request merged with the other TV's (the weaker one's limits). The first call returns
     * the capture itself; two TVs at most (CastController.MAX_TVS).
     */
    fun tap(name: String): MirrorSource = this

    /** [source] ([tap]) takes nothing more: its bus leaves the encoder and the sound, the encoder fits the TV left. */
    fun untap(source: MirrorSource) {}

    /** With two TVs: the tap (its name) whose limits the picture fits when it is strictly the weaker, else null. */
    val limitedBy: StateFlow<String?> get() = NO_LIMITER

    /** Whether a protocol carries the phone's sound to the TV of [source] ([tap]); null when the capture does not say. */
    fun soundCarriedBy(source: MirrorSource): StateFlow<Boolean>? = soundCarried
    fun setSoundOnTv(on: Boolean)
    fun setQuality(quality: Quality)

    /**
     * Lightens the encode for the phone's heat (ThermalGovernor.step): 0 as the Qualité setting says, 1 fewer frames
     * per second, 2 fewer lines too. Restarts the encoder as a quality change does.
     */
    fun setHeatStep(step: Int) {}
}

private val NO_LIMITER: StateFlow<String?> = kotlinx.coroutines.flow.MutableStateFlow(null)

/**
 * What the controller needs from Android, behind an interface so that the controller runs in JVM tests. The app's
 * implementation is AndroidCastHost.
 */
interface CastHost {
    val android: Context

    /** elapsedRealtime. */
    fun now(): Long

    /** A call, the lock screen, the heat: what pauses or lightens a running session. */
    val phone: PhoneSignals get() = PhoneSignals.Quiet

    /** The settings now. */
    suspend fun settings(): AppSettings

    /** The Wi-Fi IPv4 address, null off Wi-Fi. */
    val localAddress: String?

    /**
     * A lease on the shared local HTTP server (started on demand, stopped once no lease is left). [peer]: the address of
     * the device that will fetch from it (the server binds to the phone's address on its subnet), null when unknown.
     */
    suspend fun lease(peer: String?): CastResult<HttpLease>

    /**
     * The Wi-Fi (or Ethernet) network that reaches [peer], for a connection's sockets to go through it rather than the
     * phone's default network (mobile data, when the Wi-Fi has no internet). Null: the sockets are left unbound.
     */
    fun network(peer: String?): CastNetwork? = null

    /**
     * The devices discovery lists, as it updates them (its current list first): a reconnection finds a TV that came
     * back at another address under the same id. Discovery searches only while the app is in the foreground.
     */
    val devices: Flow<List<Device>> get() = flowOf(emptyList())

    /** Whether RECORD_AUDIO is granted (needed to capture the phone's sound). */
    fun hasAudioPermission(): Boolean

    /** Starts the mirroring service as a connected-device service, before the consent dialog shows. */
    fun prepareCapture()

    /** Starts capturing with [grant]; the handle once the projection runs. */
    suspend fun startCapture(grant: ProjectionGrant, source: ScreenSource, soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle>

    /**
     * Stops [capture], and the mirroring service when it runs no other capture (idempotent). Null: the run that has no
     * capture yet (consent declined, cancelled before the projection) lets the service go when nothing else uses it.
     * Never stops another run's capture: a late teardown of an old session leaves the new one alone.
     */
    fun stopCapture(capture: CaptureHandle?)
}
