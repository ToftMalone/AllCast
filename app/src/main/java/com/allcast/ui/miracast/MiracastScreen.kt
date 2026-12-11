package com.allcast.ui.miracast

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.HeroCard
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.util.S

/** Package of Samsung's Smart View, the system tool that mirrors to Miracast TVs on Samsung phones. */
private const val SMART_VIEW = "com.samsung.android.smartmirroring"

/**
 * Page of a Miracast-only device (spec 03 §5), and Écran tab of a device whose only way to mirror is Miracast
 * ([Device.mirrorsThroughSystem]): Allcast cannot drive Wi-Fi Direct, so the page explains why and opens the system's
 * own tool (Smart View on a Samsung phone, Android's cast settings elsewhere). The shell draws the dock (Médias
 * disabled for a Miracast-only device); the page provides the Miracast accent.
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
    val protocol = Protocol.Miracast
    // Samsung phones mirror to Miracast TVs with Smart View; elsewhere the tool, if any, is in the cast settings.
    val smartView = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
    val action = S(if (smartView) R.string.other_miracast_open_smart_view else R.string.other_miracast_open_cast)
    val failed = S(R.string.other_miracast_open_failed)
    var help by rememberSaveable { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        StatusBarSpace()
        DeviceTopBar(
            title = device.name,
            subtitle = S(R.string.other_miracast_subtitle, protocol.label),
            onBack = { vm.back() },
            trailingIcon = Sym.Help,
            onTrailing = { help = true },
        )
        Column(
            // The last item clears the dock (64 + 24 above the navigation bar).
            Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeroCard {
                ProtocolShape(protocol, size = 56.dp, color = accent.accent, glyphColor = accent.onAccent)
                Text(
                    S(if (device.kind == DeviceKind.Tv) R.string.other_miracast_hero_title_tv else R.string.other_miracast_hero_title_device),
                    Modifier.padding(top = 14.dp),
                    style = Txt.heroTitleSmall.css,
                )
                Text(
                    S(if (smartView) R.string.other_miracast_body_smart_view else R.string.other_miracast_body_cast),
                    Modifier.padding(top = 4.dp).alpha(0.85f),
                    style = Txt.body.css,
                )
            }
            NumberedStepsCard(
                S(R.string.other_miracast_steps),
                listOf(
                    S(R.string.other_miracast_step_open, action),
                    S(R.string.other_miracast_step_choose, device.name),
                    S(if (smartView) R.string.other_miracast_step_stop_smart_view else R.string.other_miracast_step_stop_cast),
                ),
            )
            TintedBanner(
                icon = Sym.Help,
                title = S(R.string.other_miracast_why_title),
                body = S(R.string.other_miracast_why_body),
                tint = accent.accent,
            )
            PillButton(
                action,
                onClick = { if (!openSystemCast(context)) toaster.show(failed) },
                modifier = Modifier.fillMaxWidth(),
                icon = Sym.OpenInNew,
                bg = accent.accent,
                fg = accent.onAccent,
                size = PillSize.Large,
            )
        }
    }
    if (help) {
        StepsHelpDialog(
            S(R.string.other_miracast_help_title),
            listOf(S(R.string.other_miracast_help_1), S(R.string.other_miracast_help_2), S(R.string.other_miracast_help_3)),
            onDismiss = { help = false },
        )
    }
}

/**
 * Opens the system's mirroring tool: Smart View when installed, else Android's cast settings, else the wireless
 * settings. False when none of them opened.
 */
private fun openSystemCast(context: Context): Boolean {
    val candidates = buildList {
        context.packageManager.getLaunchIntentForPackage(SMART_VIEW)?.let { add(it) }
        // Without package visibility the launch intent above is null even when Smart View is there: ask for it anyway.
        add(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(SMART_VIEW))
        add(Intent(Settings.ACTION_CAST_SETTINGS))
        add(Intent(Settings.ACTION_WIRELESS_SETTINGS))
    }
    return candidates.any { intent ->
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}
