package com.allcast.ui.theme

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.allcast.data.AppSettings
import com.allcast.data.ThemeMode
import com.allcast.model.Protocol

object Motion {
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /** The workhorse spring of the mockups: spring(0.8, 380). */
    fun <T> standard(): SpringSpec<T> = spring(dampingRatio = 0.8f, stiffness = 380f)

    /** Slight overshoot, used for entrances (dock, selected card). */
    fun <T> bouncy(): SpringSpec<T> = spring(dampingRatio = 0.6f, stiffness = 500f)

    fun <T> emphasized(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> = tween(ms, delay, Emphasized)
}

val AllcastShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(20.dp),
    largeIncreased = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
    extraLargeIncreased = RoundedCornerShape(32.dp),
)

/** Haptic feedback, silent when the setting is off. */
class Haptics(private val view: View, private val enabled: Boolean) {
    private fun perform(constant: Int) {
        if (enabled) view.performHapticFeedback(constant)
    }

    fun tick() = perform(HapticFeedbackConstants.CLOCK_TICK)
    fun segment() = perform(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
    fun confirm() = perform(HapticFeedbackConstants.CONFIRM)
    fun reject() = perform(HapticFeedbackConstants.REJECT)
    fun longPress() = perform(HapticFeedbackConstants.LONG_PRESS)
    fun threshold() = perform(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.CLOCK_TICK)
}

val LocalProtocolColors = staticCompositionLocalOf { ProtocolColorsLight }
val LocalHaptics = staticCompositionLocalOf<Haptics> { error("Haptics not provided") }
val LocalAppSettings = staticCompositionLocalOf { AppSettings() }
val LocalDark = staticCompositionLocalOf { false }

/** Accent roles of the protocol in focus (the mockups' protocol colours on device pages). */
val LocalAccent = staticCompositionLocalOf { ProtocolColorsLight.cast }

object AllcastTheme {
    val protocols: ProtocolColors @Composable get() = LocalProtocolColors.current
    val accent: AccentRoles @Composable get() = LocalAccent.current
    val haptics: Haptics @Composable get() = LocalHaptics.current
    val settings: AppSettings @Composable get() = LocalAppSettings.current
    val dark: Boolean @Composable get() = LocalDark.current
}

@Composable
fun isDarkTheme(settings: AppSettings): Boolean = when (settings.theme) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

/**
 * The app's theme. Dynamic colour on: the wallpaper's colours, protocol accents harmonized toward them. Off: the
 * Neutral palette. [rose] forces the Rose palette of the mockups (when the platform has no wallpaper colours, and for
 * the screenshots compared with the mockups).
 */
@Composable
fun AllcastTheme(settings: AppSettings, rose: Boolean = false, content: @Composable () -> Unit) {
    val dark = isDarkTheme(settings)
    val context = LocalContext.current
    val scheme: ColorScheme = when {
        rose -> roseColorScheme(dark)
        !settings.dynamicColor -> staticColorScheme(dark)
        else -> runCatching { if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context) }
            .getOrElse { roseColorScheme(dark) }
    }
    val harmonize = settings.dynamicColor && !rose
    val protocolColors = remember(scheme.primary, dark, harmonize) {
        if (harmonize) harmonizedProtocolColors(scheme.primary, dark)
        else if (dark) ProtocolColorsDark else ProtocolColorsLight
    }
    val view = LocalView.current
    val haptics = remember(view, settings.haptics) { Haptics(view, settings.haptics) }
    MaterialExpressiveTheme(
        colorScheme = scheme.animated(),
        typography = AllcastTypography,
        shapes = AllcastShapes,
        motionScheme = MotionScheme.expressive(),
    ) {
        // Text without an explicit color falls back to LocalContentColor, which is black by default.
        CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onSurface,
            LocalProtocolColors provides protocolColors,
            LocalHaptics provides haptics,
            LocalAppSettings provides settings,
            LocalDark provides dark,
            LocalAccent provides protocolColors.cast,
            content = content,
        )
    }
}

/** Provides the accent roles of [protocol] to the content below, cross-fading when it changes. */
@Composable
fun ProvideAccent(protocol: Protocol, content: @Composable () -> Unit) {
    val roles = LocalProtocolColors.current[protocol]
    val accent by animateColorAsState(roles.accent, tween(350, easing = Motion.Emphasized), label = "acc")
    val onAccent by animateColorAsState(roles.onAccent, tween(350, easing = Motion.Emphasized), label = "onAcc")
    val container by animateColorAsState(roles.container, tween(350, easing = Motion.Emphasized), label = "accC")
    val onContainer by animateColorAsState(roles.onContainer, tween(350, easing = Motion.Emphasized), label = "onAccC")
    CompositionLocalProvider(LocalAccent provides AccentRoles(accent, onAccent, container, onContainer), content = content)
}

@Composable
private fun ColorScheme.animated(): ColorScheme {
    val spec = tween<Color>(400, easing = Motion.Emphasized)
    @Composable fun Color.a() = animateColorAsState(this, spec, label = "scheme").value
    return copy(
        primary = primary.a(), onPrimary = onPrimary.a(),
        primaryContainer = primaryContainer.a(), onPrimaryContainer = onPrimaryContainer.a(),
        secondaryContainer = secondaryContainer.a(), onSecondaryContainer = onSecondaryContainer.a(),
        background = background.a(), onBackground = onBackground.a(),
        surface = surface.a(), onSurface = onSurface.a(), onSurfaceVariant = onSurfaceVariant.a(),
        surfaceContainerLowest = surfaceContainerLowest.a(),
        surfaceContainerLow = surfaceContainerLow.a(), surfaceContainer = surfaceContainer.a(),
        surfaceContainerHigh = surfaceContainerHigh.a(), surfaceContainerHighest = surfaceContainerHighest.a(),
        outline = outline.a(), outlineVariant = outlineVariant.a(),
        inverseSurface = inverseSurface.a(), inverseOnSurface = inverseOnSurface.a(),
        error = error.a(), onError = onError.a(),
    )
}

val cs @Composable get() = MaterialTheme.colorScheme
