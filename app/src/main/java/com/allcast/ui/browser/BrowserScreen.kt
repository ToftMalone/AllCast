package com.allcast.ui.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Protocol
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.DemoNote
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.HeroCard
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.PulseDot
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.miracast.StepsHelpDialog
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.miracast.css
import com.allcast.ui.theme.cs
import com.allcast.util.S
import io.nayuki.qrcodegen.QrCode
import java.net.Inet4Address

/** Port of the page Allcast serves to browsers (the server itself comes in a later step). */
const val BROWSER_PORT = 8080

/**
 * Mode navigateur: another screen opens Allcast's page in its browser, by the QR code or the address. Waiting state
 * (spec 03 §4): the page is served in a later step, so nothing here claims a connection. [address] is « ip:port » on the
 * phone's Wi-Fi, null without Wi-Fi (« Wi-Fi requis »).
 */
@Composable
fun BrowserScreen(
    vm: MainViewModel,
    address: String? = vm.demoBrowserAddress ?: rememberWifiIpv4()?.let { "$it:$BROWSER_PORT" },
) {
    val discovery by vm.discovery.collectAsStateWithLifecycle()
    var help by rememberSaveable { mutableStateOf(false) }
    ProvideAccent(Protocol.Browser) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            StatusBarSpace()
            DeviceTopBar(
                title = S(R.string.other_browser_title),
                subtitle = S(R.string.other_browser_subtitle),
                onBack = { vm.back() },
                trailingIcon = Sym.Help,
                onTrailing = { help = true },
            )
            Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (address != null) {
                    AddressHero(address)
                    WaitingCard()
                    DemoNote(S(R.string.demo_browser))
                } else {
                    NoWifiHero()
                }
                // The network's name only while the phone is on it.
                val ssid = discovery.ssid?.takeIf { address != null && discovery.wifiOn }
                Text(
                    if (ssid != null) S(R.string.other_browser_footnote, ssid) else S(R.string.other_browser_footnote_no_ssid),
                    Modifier.fillMaxWidth(),
                    style = Txt.caption.css,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        if (help) {
            StepsHelpDialog(
                S(R.string.other_browser_help_title),
                listOf(S(R.string.other_browser_help_1), S(R.string.other_browser_help_2), S(R.string.other_browser_help_3)),
                onDismiss = { help = false },
            )
        }
    }
}

/** Hero in the browser accent: the QR code, the address and the copy and share buttons (padding 20, r32). */
@Composable
private fun AddressHero(address: String) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val url = "http://$address"
    val copied = S(R.string.other_browser_copied)
    HeroCard(padding = PaddingValues(20.dp)) {
        QrTile(url, Modifier.align(Alignment.CenterHorizontally))
        Text(
            S(R.string.other_browser_instruction),
            Modifier.fillMaxWidth().padding(top = 16.dp).alpha(0.85f),
            style = Txt.body.css,
            textAlign = TextAlign.Center,
        )
        // One 36 dp line, the glyphs centred on it as CSS does (Google Sans Flex is taller than its line height). A
        // longer address (three-digit groups) shrinks rather than wraps.
        Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(36.dp), contentAlignment = Alignment.Center) {
            BasicText(
                address,
                Modifier.fillMaxWidth().wrapContentHeight(unbounded = true),
                style = Txt.addressDisplay.css.copy(color = LocalContentColor.current, textAlign = TextAlign.Center),
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 20.sp, maxFontSize = Txt.addressDisplay.fontSize, stepSize = 1.sp),
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val onContainer = LocalContentColor.current
            val haptics = AllcastTheme.haptics
            OutlinedPillButton(
                S(R.string.other_browser_copy),
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText(S(R.string.app_title), url))
                        haptics.confirm()
                        toaster.show(copied)
                    }
                },
                modifier = Modifier.weight(1f),
                icon = Sym.ContentCopy,
                iconFilled = true,
                fg = onContainer,
                stroke = onContainer,
                size = PillSize.Medium,
            )
            OutlinedPillButton(
                S(R.string.other_browser_share),
                onClick = { share(context, url) },
                modifier = Modifier.weight(1f),
                icon = Sym.Share,
                iconFilled = true,
                fg = onContainer,
                stroke = onContainer,
                size = PillSize.Medium,
            )
        }
    }
}

/** No Wi-Fi: no address to show, and the way to the Wi-Fi panel. */
@Composable
private fun NoWifiHero() {
    val context = LocalContext.current
    HeroCard(padding = PaddingValues(20.dp)) {
        Box(
            Modifier.align(Alignment.CenterHorizontally).size(72.dp).clip(CircleShape).background(AllcastTheme.accent.accent),
            contentAlignment = Alignment.Center,
        ) {
            Symbol(Sym.WifiOff, size = 36.dp, tint = AllcastTheme.accent.onAccent, description = null)
        }
        Text(
            S(R.string.other_browser_wifi_title),
            Modifier.fillMaxWidth().padding(top = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = Txt.heroTitleSmall.css,
            textAlign = TextAlign.Center,
        )
        Text(
            S(R.string.other_browser_wifi_body),
            Modifier.fillMaxWidth().padding(top = 4.dp).alpha(0.85f),
            style = Txt.body.css,
            textAlign = TextAlign.Center,
        )
        val onContainer = LocalContentColor.current
        OutlinedPillButton(
            S(R.string.other_browser_wifi_action),
            onClick = {
                runCatching { context.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .recoverCatching { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            icon = Sym.Wifi,
            iconFilled = true,
            fg = onContainer,
            stroke = onContainer,
            size = PillSize.Medium,
        )
    }
}

/** Waiting card: a pulsing dot in the accent, « En attente d’un écran… » and what to do meanwhile. */
@Composable
private fun WaitingCard() {
    SectionCard(Modifier.semantics(mergeDescendants = true) {}) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
            PulseDot(AllcastTheme.accent.accent, size = 12.dp, modifier = Modifier.padding(top = 4.dp))
            Column(Modifier.weight(1f)) {
                Text(S(R.string.other_browser_waiting_title), style = Txt.buttonMedium.css, color = cs.onSurface)
                Spacer(Modifier.height(2.dp))
                Text(S(R.string.other_browser_waiting_body), style = Txt.supporting.css, color = cs.onSurfaceVariant)
            }
        }
    }
}

/** White 216 dp tile (r24, padding 16) holding the QR code of [payload], dark modules in both themes so it scans. */
@Composable
private fun QrTile(payload: String, modifier: Modifier = Modifier) {
    val qr = remember(payload) { runCatching { QrCode.encodeText(payload, QrCode.Ecc.MEDIUM) }.getOrNull() }
    val description = S(R.string.other_browser_qr_a11y)
    Box(
        modifier
            .size(216.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(QrBackground)
            .padding(16.dp)
            .semantics { contentDescription = description; role = Role.Image },
    ) {
        if (qr != null) {
            Canvas(Modifier.fillMaxSize()) {
                val n = qr.size
                val unit = size.minDimension / n
                // Runs of dark modules, snapped to whole pixels so neighbouring modules leave no seams.
                for (y in 0 until n) {
                    val top = Math.round(y * unit).toFloat()
                    val bottom = Math.round((y + 1) * unit).toFloat()
                    var x = 0
                    while (x < n) {
                        if (!qr.getModule(x, y)) { x++; continue }
                        val start = x
                        while (x < n && qr.getModule(x, y)) x++
                        val left = Math.round(start * unit).toFloat()
                        val right = Math.round(x * unit).toFloat()
                        drawRect(QrModules, Offset(left, top), Size(right - left, bottom - top))
                    }
                }
            }
        }
    }
}

/** The QR tile keeps the mockup's fixed colours in both themes, so it scans. */
private val QrBackground = Color(0xFFFFFFFF)
private val QrModules = Color(0xFF1A1113)

private fun share(context: Context, url: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
    runCatching { context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/**
 * The phone's IPv4 address on Wi-Fi, followed live (null without Wi-Fi): read from the link properties of the Wi-Fi
 * network, the active one first.
 */
@Composable
fun rememberWifiIpv4(): String? {
    val context = LocalContext.current
    val cm = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    var ip by remember { mutableStateOf(cm?.let { currentWifiIpv4(it) }) }
    DisposableEffect(cm) {
        if (cm == null) return@DisposableEffect onDispose {}
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                ip = currentWifiIpv4(cm) ?: ipv4Of(linkProperties)
            }

            override fun onLost(network: Network) {
                ip = currentWifiIpv4(cm)
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val registered = runCatching { cm.registerNetworkCallback(request, callback, Handler(Looper.getMainLooper())) }.isSuccess
        onDispose { if (registered) runCatching { cm.unregisterNetworkCallback(callback) } }
    }
    return ip
}

private fun currentWifiIpv4(cm: ConnectivityManager): String? = runCatching {
    val active = cm.activeNetwork
    val isWifi = active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    if (!isWifi) null else cm.getLinkProperties(active)?.let { ipv4Of(it) }
}.getOrNull()

private fun ipv4Of(lp: LinkProperties): String? =
    lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
