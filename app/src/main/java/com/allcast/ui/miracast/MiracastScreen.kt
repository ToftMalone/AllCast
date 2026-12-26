package com.allcast.ui.miracast

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.HelpTopic
import com.allcast.model.Protocol
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.HeroCard
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.device.DeviceProtocolChoice
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S

/**
 * Page of a Miracast-only device (spec 03 §5), and Écran tab of a device whose only way to mirror is Miracast
 * ([Device.mirrorsThroughSystem]): Allcast cannot drive Wi-Fi Direct, so the page explains why and opens the system's
 * own tool (Smart View on a Samsung phone, Android's cast settings elsewhere). The shell draws the dock; the page
 * provides the Miracast accent.
 */
@Composable
fun MiracastScreen(vm: MainViewModel, device: Device) {
    // The device may also play files over another protocol: this page is about its Miracast side only.
    ProvideAccent(Protocol.Miracast) { MiracastPage(vm, device) }
}

@Composable
private fun MiracastPage(vm: MainViewModel, device: Device) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val protocol = Protocol.Miracast
    // Samsung phones mirror to Miracast TVs with Smart View; elsewhere the tool, if any, is in the cast settings, and a
    // phone whose Android says it has no Wi-Fi Display (a Pixel) has none: the page says so.
    val phone = remember { vm.phoneMiracast() }
    val smartView = phone == PhoneMiracast.SmartView
    val action = S(if (smartView) R.string.other_miracast_open_smart_view else R.string.other_miracast_open_cast)
    val failed = S(R.string.other_miracast_open_failed)
    val smartViewFailed = S(R.string.other_miracast_smart_view_failed)
    val handOff = {
        haptics.confirm()
        when (openSystemCast(context) { opened, detail -> vm.journalHandOff(device.name, opened, detail) }) {
            HandOff.Opened -> Unit
            HandOff.SmartViewFailed -> toaster.show(smartViewFailed)
            HandOff.Failed -> toaster.show(failed)
        }
    }
    // A TV found from its own LAN announcement whose receiver Wi-Fi Direct does not see yet: what to open on it first.
    val tvStep = device.platform?.openStep?.takeIf { !device.receiverListening }

    // The status bar's space and the top bar stay put; the page scrolls under them (as the device's Écran tab).
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))) {
        StatusBarSpace()
        DeviceTopBar(
            title = device.name,
            subtitle = S(R.string.other_miracast_subtitle, protocol.label),
            onBack = { vm.back() },
            trailingIcon = Sym.Help,
            onTrailing = { vm.openHelp(HelpTopic.Miracast) },
        )
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                // The last item clears the dock (All Radio Tools' 128 dp dock space).
                .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 128.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Miracast picked on the Écran tab of a device that has other protocols: the choice stays, so another can
            // be picked back (nothing for a Miracast-only device).
            val protocols: @Composable () -> Unit = { DeviceProtocolChoice(vm, device) }
            if (device.mirrorsThroughSystem) com.allcast.ui.share.ShareNotHere(vm)
            if (phone == PhoneMiracast.None) {
                NoMiracastOnPhone(action = S(R.string.other_miracast_open_anyway), onOpen = handOff, protocols = protocols)
            } else {
                HeroCard {
                    ProtocolShape(protocol, size = 56.dp, color = accent.accent, glyphColor = accent.onAccent)
                    Text(
                        S(if (device.kind == DeviceKind.Tv) R.string.other_miracast_hero_title_tv else R.string.other_miracast_hero_title_device),
                        Modifier.padding(top = 14.dp),
                        style = Txt.heroTitleSmall.css,
                    )
                    Text(
                        S(
                            when (phone) {
                                PhoneMiracast.SmartView -> R.string.other_miracast_body_smart_view
                                PhoneMiracast.System -> R.string.other_miracast_body_system
                                else -> R.string.other_miracast_body_cast
                            },
                        ),
                        Modifier.padding(top = 4.dp).alpha(0.85f),
                        style = Txt.body.css,
                    )
                }
                protocols()
                val steps = listOfNotNull(
                    tvStep?.let { S(it) },
                    S(R.string.other_miracast_step_open, action),
                    S(R.string.other_miracast_step_choose, device.name),
                    S(if (smartView) R.string.other_miracast_step_stop_smart_view else R.string.other_miracast_step_stop_cast),
                )
                NumberedStepsCard(
                    if (steps.size == 3) S(R.string.other_miracast_steps) else P(R.plurals.other_miracast_steps_n, steps.size, steps.size),
                    steps,
                )
                // Right after the steps, which name it: the notes below may go under the dock, not the page's one action.
                PillButton(
                    action,
                    onClick = handOff,
                    modifier = Modifier.fillMaxWidth(),
                    icon = Sym.OpenInNew,
                    bg = accent.accent,
                    fg = accent.onAccent,
                    size = PillSize.Large,
                    maxLines = 2,
                )
                if (device.platform?.alwaysListening == true) {
                    TintedBanner(
                        icon = Sym.Info,
                        title = S(R.string.other_miracast_roku_title),
                        body = S(R.string.other_miracast_roku_body),
                        tint = accent.accent,
                    )
                }
                TintedBanner(
                    icon = Sym.Help,
                    title = S(R.string.other_miracast_why_title),
                    body = S(R.string.other_miracast_why_body),
                    tint = accent.accent,
                )
            }
            // The third way to cast needs a protocol Allcast speaks itself: said rather than offered.
            Text(
                S(R.string.miracast_no_media), Modifier.fillMaxWidth(),
                style = Txt.caption, color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * The page on a phone whose Android says it has no Miracast sender ([PhoneMiracast.None]): what the user can do
 * instead, and the system's cast settings all the same, in case the phone's maker put a sender there anyway.
 */
@Composable
private fun NoMiracastOnPhone(action: String, onOpen: () -> Unit, protocols: @Composable () -> Unit) {
    val accent = AllcastTheme.accent
    HeroCard {
        ProtocolShape(Protocol.Miracast, size = 56.dp, color = accent.accent, glyphColor = accent.onAccent)
        Text(S(R.string.other_miracast_no_phone_title), Modifier.padding(top = 14.dp), style = Txt.heroTitleSmall.css)
        Text(S(R.string.other_miracast_no_phone_body), Modifier.padding(top = 4.dp).alpha(0.85f), style = Txt.body.css)
    }
    protocols()
    // Two separate ways out, either one: no step numbers.
    OptionsCard(
        S(R.string.other_miracast_no_phone_options),
        listOf(Sym.Cast to S(R.string.other_miracast_no_phone_receiver), Sym.Cable to S(R.string.other_miracast_no_phone_cable)),
    )
    SmallTextButton(action, onOpen, icon = Sym.OpenInNew, color = accent.accent)
}

private enum class HandOff { Opened, SmartViewFailed, Failed }

/**
 * Reads whether this phone has a Miracast sender ([SystemCast.phoneMiracast]): a Samsung or Smart View installed, else
 * the framework's `config_enableWifiDisplay` (a resource, not a hidden API; null when it cannot be read). Returns the
 * value and what it was read from, for the technical journal.
 */
@android.annotation.SuppressLint("DiscouragedApi")
internal fun readPhoneMiracast(context: Context): Pair<PhoneMiracast, String> {
    val samsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
    val smartView = smartViewInstalled(context)
    val wfd = runCatching {
        val system = Resources.getSystem()
        val id = system.getIdentifier("config_enableWifiDisplay", "bool", "android")
        if (id == 0) null else system.getBoolean(id)
    }.getOrNull()
    val value = SystemCast.phoneMiracast(samsung || smartView, wfd)
    return value to "maker ${Build.MANUFACTURER}, Smart View ${if (smartView) "installed" else "absent"}, " +
        "config_enableWifiDisplay ${wfd?.toString() ?: "unreadable"}"
}

/**
 * Opens the system's mirroring tool: on a phone with Smart View, its device picker (never Android's cast settings,
 * which on One UI are a Google Cast page that finds no Miracast screen); elsewhere the cast settings, else the
 * wireless settings ([SystemCast.candidates]). Each entry is tried in order, the next one only when startActivity
 * throws; [journal] gets which one opened and what failed before it.
 */
private fun openSystemCast(context: Context, journal: (opened: Boolean, detail: String) -> Unit): HandOff {
    val smartView = smartViewInstalled(context)
    val launcher = if (smartView) context.packageManager.getLaunchIntentForPackage(SystemCast.SMART_VIEW)?.component?.className else null
    val candidates = SystemCast.candidates(smartView, launcher)
    val failures = mutableListOf<String>()
    for (entry in candidates) {
        val intent = Intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        entry.action?.let { intent.action = it }
        if (entry.pkg != null && entry.cls != null) intent.setClassName(entry.pkg, entry.cls)
        val error = runCatching { context.startActivity(intent) }.exceptionOrNull()
        if (error == null) {
            journal(true, buildString {
                append(entry.name).append(" opened (").append(entry.describe()).append(')')
                if (failures.isNotEmpty()) append("; before: ").append(failures.joinToString("; "))
            })
            return HandOff.Opened
        }
        failures += "${entry.name} (${entry.describe()}): ${error.javaClass.simpleName}"
    }
    journal(false, "nothing opened" + (if (smartView) ", Smart View installed" else "") + ": " + failures.joinToString("; "))
    return if (smartView) HandOff.SmartViewFailed else HandOff.Failed
}

/** Smart View is installed and enabled (visible through the manifest's `<queries>`). */
private fun smartViewInstalled(context: Context): Boolean =
    runCatching { context.packageManager.getApplicationInfo(SystemCast.SMART_VIEW, 0).enabled }.getOrDefault(false)
