package com.allcast

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.allcast.ui.AllcastApp

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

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
    }

    // Discovery runs while the app is on screen: sockets, the multicast lock and Wi-Fi Direct are released as soon as
    // it leaves (another app, the screen off, Android's settings). A recreation (dark mode, font size, rotation on a
    // large screen) keeps it running: start() does nothing when it already runs.
    override fun onStart() {
        super.onStart()
        (application as? AllcastApplication)?.discovery?.start()
    }

    override fun onStop() {
        if (!isChangingConfigurations) (application as? AllcastApplication)?.discovery?.stop()
        super.onStop()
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

/** The longest wait for the icon's animation to end (1 000 ms, and some margin). */
private const val SPLASH_MAX_WAIT_MS = 1_200L

/** How long the launch screen takes to fade. */
internal const val SPLASH_EXIT_MS = 280L

/** The icon grows 15 % while the screen fades. */
internal const val SPLASH_ICON_GROWTH = 0.15f
