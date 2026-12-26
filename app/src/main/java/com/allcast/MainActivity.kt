package com.allcast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.allcast.capture.ProjectionConsent
import com.allcast.cast.CastController
import com.allcast.cast.ProjectionGrant
import com.allcast.session.CastNotifications
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val cast: CastController? get() = (application as? AllcastApplication)?.cast

    /** A system dialog of the cast flow is showing (kept across a recreation, so that it is not asked twice). */
    private var asking = false

    // The screen capture consent, then the controller connects.
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        asking = false
        cast?.onConsent(if (r.resultCode == RESULT_OK && r.data != null) ProjectionGrant(r.resultCode, r.data) else null, hasAudio())
    }

    // RECORD_AUDIO for « Son sur la TV » (playback capture; the microphone is never recorded).
    private val audio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asking = false
        // The controller's request as it is now (also after a recreation): a cast cancelled while this dialog showed
        // (« Arrêter » in the notification) asks for no consent any more, and nothing follows.
        when (val r = cast?.requests?.value) {
            is CastController.Request.Consent -> askConsent(r)
            CastController.Request.AudioPermission -> cast?.onAudioPermission(granted)
            null -> Unit
        }
    }

    private fun hasAudio() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun askConsent(c: CastController.Request.Consent) {
        val started = runCatching { consent.launch(ProjectionConsent.intent(this, c.source)) }.isSuccess
        asking = started
        if (!started) cast?.onConsent(null)
    }

    private fun handle(request: CastController.Request?) {
        if (request == null || asking) return
        asking = true
        when (request) {
            is CastController.Request.Consent ->
                if (request.audio && !hasAudio()) audio.launch(Manifest.permission.RECORD_AUDIO)
                else askConsent(request)
            CastController.Request.AudioPermission -> audio.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /**
     * Opened from the notification or the tile: the cast (its connection while it starts) or the home screen. Another
     * app's page is ignored.
     */
    private fun openFrom(intent: Intent?) {
        val page = CastNotifications.pageToOpen(
            intent?.getStringExtra(CastNotifications.EXTRA_OPEN),
            intent?.getStringExtra(CastNotifications.EXTRA_OPEN_TOKEN),
        )
        when (page) {
            CastNotifications.OPEN_SESSION -> vm.openSession()
            CastNotifications.OPEN_HOME -> vm.home()
            CastNotifications.OPEN_UPDATE -> vm.checkForUpdate()
        }
        intent?.removeExtra(CastNotifications.EXTRA_OPEN)
        intent?.removeExtra(CastNotifications.EXTRA_OPEN_TOKEN)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_ASKING, asking)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A language change only recreates the activity, while some labels were built once in the old language:
        // start a fresh process so every text follows the new one.
        val started = (application as? AllcastApplication)?.startLocale
        if (started != null && started != resources.configuration.locales[0]) {
            startActivity(Intent.makeRestartActivityTask(componentName))
            Runtime.getRuntime().exit(0)
            return
        }
        // The animated launch screen (themes.xml): the icon ends its animation, then the screen fades onto the app.
        runCatching { splashScreen.setOnExitAnimationListener { leaveSplashScreen(it, window.decorView) } }
        enableEdgeToEdge()
        setContent { AllcastApp(vm) }
        asking = savedInstanceState?.getBoolean(KEY_ASKING) == true
        if (savedInstanceState == null) {
            com.allcast.update.UpdateWatch.clear(this)
            openFrom(intent)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                cast?.requests?.collect { handle(it) }
            }
        }
    }

    // Discovery runs while the app is on screen: sockets, the multicast lock and Wi-Fi Direct are released as soon as
    // it leaves (another app, the screen off, Android's settings). A recreation (dark mode, font size, rotation on a
    // large screen) keeps it running: start() does nothing when it already runs.
    override fun onStart() {
        super.onStart()
        (application as? AllcastApplication)?.discovery?.start()
        if (cast?.casting == true) measureFirstFrame()
    }

    /**
     * Back in the foreground during a cast: one journal line with the time from now to the first frame drawn, and
     * whether discovery already listed the cast's device then (the owner's log tells how long the app took to show).
     */
    private fun measureFirstFrame() {
        val start = SystemClock.uptimeMillis()
        val decor = window.decorView
        val observer = decor.viewTreeObserver
        val listener = object : ViewTreeObserver.OnDrawListener {
            var done = false
            override fun onDraw() {
                if (done) return
                done = true
                val ms = SystemClock.uptimeMillis() - start
                // Not from within onDraw: Android forbids removing a draw listener there.
                decor.post {
                    if (observer.isAlive) observer.removeOnDrawListener(this) else decor.viewTreeObserver.removeOnDrawListener(this)
                    cast?.journalResume(ms) { id -> vm.devices.value.any { it.id == id } }
                }
            }
        }
        observer.addOnDrawListener(listener)
    }

    /** What another app shared, when this page was last in sight. */
    private var shareSeen: com.allcast.share.Share? = null

    override fun onStop() {
        shareSeen = (application as? AllcastApplication)?.share?.share?.value
        if (!isChangingConfigurations) (application as? AllcastApplication)?.let {
            it.discovery.stop()
            // « Tester ma TV » is for whoever looks at it: it never goes on behind another app.
            it.cast.cancelTest(com.allcast.cast.TvTestStop.Background)
        }
        super.onStop()
    }

    override fun onDestroy() {
        // Closed for good, and with it the right to read what another app shared. Not what came since: this may run a
        // while after the page is gone.
        val share = (application as? AllcastApplication)?.share
        if (isFinishing && shareSeen != null && share?.share?.value === shareSeen) share?.leave()
        super.onDestroy()
    }
}

/**
 * How the launch screen leaves: the animated icon plays to its end (the app is often ready before, and the system would
 * cut it short), then the icon grows a little while the screen fades onto the app. Once its exit is listened to, the
 * system no longer removes the screen by itself: `remove()` is certain, errors included, and the wait is capped.
 */
internal fun leaveSplashScreen(splash: android.window.SplashScreenView, host: android.view.View) {
    val start = splash.iconAnimationStart
    val duration = splash.iconAnimationDuration
    val remaining = if (start != null && duration != null) {
        (start.toEpochMilli() + duration.toMillis() - System.currentTimeMillis()).coerceIn(0L, SPLASH_MAX_WAIT_MS)
    } else 0L
    val icon = splash.iconView
    val exit = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
        this.duration = SPLASH_EXIT_MS
        interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        addUpdateListener { anim ->
            val f = anim.animatedValue as Float
            runCatching {
                // Through View.setAlpha: the animated icon is a SurfaceView, which does not follow its parent's opacity.
                splash.alpha = 1f - f
                if (icon is android.view.SurfaceView) icon.alpha = 1f - f
                icon?.scaleX = 1f + SPLASH_ICON_GROWTH * f
                icon?.scaleY = 1f + SPLASH_ICON_GROWTH * f
            }.onFailure { anim.cancel() }
        }
        // Called after a cancel too.
        addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                splash.remove()
            }
        })
    }
    host.postDelayed({ runCatching { exit.start() }.onFailure { splash.remove() } }, remaining)
}

private const val KEY_ASKING = "allcast.asking"

/** The longest wait for the icon's animation to end (1 000 ms, and some margin). */
private const val SPLASH_MAX_WAIT_MS = 1_200L

/** How long the launch screen takes to fade. */
internal const val SPLASH_EXIT_MS = 280L

/** The icon grows 15 % while the screen fades. */
internal const val SPLASH_ICON_GROWTH = 0.15f
