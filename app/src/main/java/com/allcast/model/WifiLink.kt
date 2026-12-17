package com.allcast.model

import android.annotation.SuppressLint
import android.net.wifi.ScanResult

/**
 * The phone's own Wi-Fi link to the box, as Android reports it (WifiInfo): its signal, its frequency, its transmit
 * link speed and its Wi-Fi standard. Read live for the session's technical info; never stored. The bounds and words
 * are All Radio Tools' (util/Signal.kt, data/WifiAdvisor.kt, data/WifiRepository.kt).
 */
data class WifiLink(
    val rssiDbm: Int,
    val frequencyMhz: Int,
    /** Transmit link speed (Mb/s), null when Android does not give it. */
    val txMbps: Int?,
    /** ScanResult.WIFI_STANDARD_*, null when unknown. */
    val standard: Int?,
) {
    val band: WifiBand? get() = bandOf(frequencyMhz)

    val word: SignalWord get() = signalWord(rssiDbm)

    /** Weak enough for the picture to stutter: All Radio Tools' roaming threshold (−67 dBm). */
    val weak: Boolean get() = rssiDbm <= WEAK_RSSI

    /** What to do about a weak link (null when it is not weak): on 2.4 GHz, also the box's 5 GHz network. */
    val tip: WifiTip? get() = when {
        !weak -> null
        band == WifiBand.B24 -> WifiTip.CloserOr5GHz
        else -> WifiTip.Closer
    }

    val standardName: WifiStandard? get() = standardOf(standard, band)

    /**
     * Whether the weak-link tip shows after this reading, given whether it showed before ([wasWeak]): it shows at
     * [WEAK_RSSI] and goes only once back at [STRONG_AGAIN_RSSI] (no blinking around −67).
     */
    fun weakAfter(wasWeak: Boolean): Boolean = when {
        weak -> true
        rssiDbm >= STRONG_AGAIN_RSSI -> false
        else -> wasWeak
    }

    companion object {
        /** All Radio Tools' WifiAdvisor.ROAM_WEAK_RSSI. */
        const val WEAK_RSSI = -67
        /** The weak-link tip goes only once the signal is back to this (no blinking around −67). */
        const val STRONG_AGAIN_RSSI = -64

        /** WifiInfo's placeholder RSSI when it has none (WifiInfo.INVALID_RSSI). */
        const val INVALID_RSSI = -127

        /** Whether a WifiInfo reading is a real one (getConnectionInfo may give placeholders on newer Android). */
        fun valid(rssi: Int, frequencyMhz: Int): Boolean = rssi > INVALID_RSSI && frequencyMhz > 0

        /** The transmit link speed, else the link speed (Android 10 and earlier fill only that one), else null. */
        fun linkSpeedOf(txMbps: Int, linkMbps: Int): Int? = txMbps.takeIf { it > 0 } ?: linkMbps.takeIf { it > 0 }
    }
}

enum class WifiBand { B24, B5, B6 }

/** All Radio Tools' CoverageTool.bandOf: 2.4 GHz (2400–2500 MHz), 5 GHz (4900–5900), 6 GHz (5925–7125), else null. */
fun bandOf(mhz: Int): WifiBand? = when (mhz) {
    in 2400..2500 -> WifiBand.B24
    in 4900..5900 -> WifiBand.B5
    in 5925..7125 -> WifiBand.B6
    else -> null
}

/** All Radio Tools' words for a Wi-Fi signal (util/Signal.kt wifiQualityLabel). */
enum class SignalWord { Excellent, Good, Fair, Weak }

/** > −55 dBm excellent, > −67 good, > −75 fair, else weak (All Radio Tools' bounds). */
fun signalWord(rssi: Int): SignalWord = when {
    rssi > -55 -> SignalWord.Excellent
    rssi > -67 -> SignalWord.Good
    rssi > -75 -> SignalWord.Fair
    else -> SignalWord.Weak
}

/** What to do about a weak link. */
enum class WifiTip { CloserOr5GHz, Closer }

/** A Wi-Fi standard as All Radio Tools names it (data/WifiRepository.kt standardLabel), plus Wi-Fi 6E. */
enum class WifiStandard { Legacy, N, AC, AX, AX6E, BE, AD }

/**
 * The standard of ScanResult.WIFI_STANDARD_* [std] on [band]: All Radio Tools' list, plus an Allcast addition, Wi-Fi
 * 6E for 802.11ax on 6 GHz; null when unknown.
 */
@SuppressLint("InlinedApi")
fun standardOf(std: Int?, band: WifiBand?): WifiStandard? = when (std) {
    ScanResult.WIFI_STANDARD_LEGACY -> WifiStandard.Legacy
    ScanResult.WIFI_STANDARD_11N -> WifiStandard.N
    ScanResult.WIFI_STANDARD_11AC -> WifiStandard.AC
    ScanResult.WIFI_STANDARD_11AX -> if (band == WifiBand.B6) WifiStandard.AX6E else WifiStandard.AX
    ScanResult.WIFI_STANDARD_11BE -> WifiStandard.BE
    ScanResult.WIFI_STANDARD_11AD -> WifiStandard.AD
    else -> null
}
