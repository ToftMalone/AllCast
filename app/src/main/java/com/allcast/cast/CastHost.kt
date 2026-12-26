package com.allcast.cast

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.PhotoScene
import com.allcast.model.PrivateGuard
import com.allcast.model.ScreenSource
import com.allcast.model.TvCard
import com.allcast.stream.HttpLease
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

/** The user's MediaProjection consent (the result of createScreenCaptureIntent). [data] is null only in tests. */
class ProjectionGrant(val resultCode: Int, val data: Intent?)

/**
 * The photos and videos of a session (ScreenSource.Media, capture/media/MediaCapture.kt), as the controller drives them.
 * Every call returns at once; [state] tells what came of it.
 */
interface MediaRemote {
    val state: StateFlow<MediaOnTv>

    /**
     * Puts [item] on the TV; the TV keeps what it shows until it is ready, and for good when it cannot be read
     * ([MediaOnTv.failure]). The one already on the TV: a paused video goes on, one that ended starts again.
     */
    fun show(item: MediaItem)

    /**
     * The photos the user may well ask for next, the likeliest first: read in advance as far as the phone can afford it,
     * so that they show at once. Nothing of it shows, and one that cannot be read says nothing. Replaces the last call's.
     */
    fun prepare(items: List<MediaItem>) {}

    /** Play or pause the video on the TV; once ended, from the start. */
    fun togglePlay()

    /** Plays the video on the TV if it does not already; once ended, from the start. */
    fun play()

    fun seekTo(ms: Long)

    /** The photo on the TV, null while something else is. */
    val photo: StateFlow<PhotoOnTv?> get() = NO_PHOTO

    /** Shows a part of the photo on the TV, a drawing and a pointer on it, as [scene] says; null: the whole photo, plain. Ignored for another photo. */
    fun showPhotoAs(scene: PhotoScene?) {}

    /**
     * The controller's own: while [held] (a pause, a lost TV until its receiver runs again, a call) the video stands
     * still; after it, it goes on if the user left it playing. Nothing else stops or starts it for the session's sake.
     */
    fun setHeld(held: Boolean)
}

private val NO_PHOTO: StateFlow<PhotoOnTv?> = MutableStateFlow(null)

/**
 * The capture running for a session, as the controller drives it: the phone's screen (capture/ScreenCapture.kt), or the
 * photos and videos chosen in Allcast (capture/media/MediaCapture.kt).
 */
interface CaptureHandle : MirrorSource {
    /** The photos and videos this capture shows, null for a capture of the screen. */
    val media: MediaRemote? get() = null

    /** The steps of « Tester ma TV », null for any capture but the test's (capture/TestCapture.kt). */
    val test: TestRemote? get() = null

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
     * With a card, only once the card's pictures went for a few seconds (CastController.CARD_SETTLE_MS), so that the TV
     * shows the card and keeps it.
     */
    fun setIdle(idle: Boolean) {}

    /** Whether this capture can show a card on the TV instead of the screen ([showCard]); false until it runs. */
    val cardsOnTv: Boolean get() = false

    /**
     * Shows [card] instead of the screen (null: the screen again, at once): drawn at once and again a few times a
     * second for as long as it shows. Returns the time (µs, the encoder's output time) of a key frame that is the card's
     * own picture, once it is encoded, or null: no relay, an idle encoder, or a second passed. A private app in sight
     * ([privateApp]) keeps the Private card whatever is asked here.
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
     * What « Max » reaches for the receiver's request (QualityPolicy.reach): known once a protocol opened the capture,
     * null before; null for a capture that does not say.
     */
    val reach: StateFlow<com.allcast.model.QualityReach?>? get() = null

    /** Where adaptive « Auto » stands (capture/AutoQuality.kt); null in another quality or on a path that does not adapt. */
    val autoLevel: StateFlow<com.allcast.model.AutoLevel?>? get() = null

    fun setSoundOnTv(on: Boolean)
    fun setQuality(quality: Quality)

    /**
     * Lightens the encode for the phone's heat (ThermalGovernor.step): 0 as the Qualité setting says, 1 fewer frames
     * per second, 2 fewer lines too. Restarts the encoder as a quality change does.
     */
    fun setHeatStep(step: Int) {}
}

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
     * phone's default network (mobile data, when the Wi-Fi has no internet); the phone's own hotspot when [peer] is
     * connected to it. Null: the sockets are left unbound.
     */
    fun network(peer: String?): CastNetwork? = null

    /**
     * Whether the phone is on its local network (Wi-Fi or Ethernet), the one that reaches [peer]: as it is now, at once,
     * then each time the phone leaves it or comes back. A host that cannot tell ends it without a word (the default);
     * so must one whose [peer] is not reached that way, such as a TV on the phone's own hotspot. Collected only while a
     * cast is lost ([CastController]): it may cost something only then.
     */
    fun phoneOnLan(peer: String?): Flow<Boolean> = emptyFlow()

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
     * Starts a cast of the photos and videos chosen in Allcast: no consent, no projection, the service as a
     * connected-device one. Allcast is on screen. The « Choosing » card shows until something is chosen.
     */
    suspend fun startMedia(soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> =
        CastResult.Err(CastError.CaptureFailed("no media capture"))

    /**
     * Starts the test picture of « Tester ma TV »: no consent, no projection, nothing of the phone, the service as a
     * connected-device one. Allcast is on screen.
     */
    suspend fun startTest(quality: Quality): CastResult<CaptureHandle> = CastResult.Err(CastError.CaptureFailed("no test capture"))

    /**
     * Stops [capture], and the mirroring service when it runs no other capture (idempotent). Null: the run that has no
     * capture yet (consent declined, cancelled before the projection) lets the service go when nothing else uses it.
     * Never stops another run's capture: a late teardown of an old session leaves the new one alone.
     */
    fun stopCapture(capture: CaptureHandle?)
}
