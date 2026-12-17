package com.allcast.ui.miracast

/**
 * Whether this phone can send its screen over Miracast at all, as far as Allcast can tell:
 * - [SmartView]: a Samsung phone (Smart View, its maker's or installed);
 * - [System]: Android says it has Wi-Fi Display (the framework's `config_enableWifiDisplay` is true): the phone's
 *   maker kept a Miracast sender in its cast settings (Xiaomi, Oppo, OnePlus, Motorola…);
 * - [None]: that setting is readable and false, as on a Pixel or stock Android, which have no Miracast sender;
 * - [Unknown]: the setting could not be read. Never taken for [None]: the page then says « if this phone supports
 *   Miracast », as before.
 */
enum class PhoneMiracast { SmartView, System, None, Unknown }

/**
 * Where a Miracast page sends the user (Allcast cannot drive Wi-Fi Direct: CONFIGURE_WIFI_DISPLAY is signature-only).
 * Pure data, so the order is a function of what is installed and can be tested without Android; MiracastScreen.kt
 * turns each entry into an Intent and tries them in order, the next one only when startActivity throws.
 *
 * Sources and confidence: docs/research/android-platform.md §8.3.
 */
object SystemCast {
    /** Package of Samsung's Smart View, the system tool that mirrors to Miracast screens on Samsung phones. */
    const val SMART_VIEW = "com.samsung.android.smartmirroring"

    const val ACTION_MAIN = "android.intent.action.MAIN"
    const val ACTION_CAST_SETTINGS = "android.settings.CAST_SETTINGS"
    const val ACTION_WIRELESS_SETTINGS = "android.settings.WIRELESS_SETTINGS"

    /** Smart View's device picker, the dialog its Quick settings tile opens. */
    const val SMART_VIEW_PICKER = "$SMART_VIEW.CastingDialog"

    /** Smart View's activity of One UI 3 and 4 (Android 11, 12); "Activity not found" reported on Android 13. */
    const val SMART_VIEW_ACTIVITY = "$SMART_VIEW.CastingActivity"

    /** The picker's action from before Smart View (Samsung's Settings, Android 4 to 6). */
    const val ACTION_SAMSUNG_WFD_PICKER = "com.samsung.wfd.LAUNCH_WFD_PICKER_DLG"

    /**
     * One way to open the system's tool: an [action], an explicit component ([pkg]/[cls]), or both. [name] is what
     * the technical journal says opened.
     */
    data class Entry(val name: String, val action: String? = null, val pkg: String? = null, val cls: String? = null) {
        /** For the journal: the component, short form, or the action. */
        fun describe(): String = if (pkg != null && cls != null) {
            "$pkg/${if (cls.startsWith("$pkg.")) cls.removePrefix(pkg) else cls}"
        } else {
            action.orEmpty()
        }
    }

    /**
     * The entries to try, best first.
     *
     * - [smartView]: Smart View is installed and enabled (seen through the manifest's `<queries>`). Then only its own
     *   entries: on One UI, Android's cast settings are a Google Cast page that finds no Miracast screen, so they are
     *   never offered while Smart View is there; if none of its entries opens, the page tells the user to open it
     *   from Quick settings.
     * - [smartViewLauncher]: the class of Smart View's launcher activity, if it has one (recent One UI has none).
     *
     * Elsewhere: Android's cast settings (where the phone's maker puts Miracast, if it supports it), then the
     * wireless settings.
     */
    /**
     * [PhoneMiracast] from what the phone shows: [smartView] (a Samsung or Smart View installed) and [wfdConfig], the
     * framework's `config_enableWifiDisplay` (null: unreadable).
     */
    fun phoneMiracast(smartView: Boolean, wfdConfig: Boolean?): PhoneMiracast = when {
        smartView -> PhoneMiracast.SmartView
        wfdConfig == true -> PhoneMiracast.System
        wfdConfig == false -> PhoneMiracast.None
        else -> PhoneMiracast.Unknown
    }

    fun candidates(smartView: Boolean, smartViewLauncher: String? = null): List<Entry> =
        if (smartView) {
            buildList {
                add(Entry("Smart View picker", ACTION_MAIN, SMART_VIEW, SMART_VIEW_PICKER))
                if (smartViewLauncher != null && smartViewLauncher != SMART_VIEW_PICKER) {
                    add(Entry("Smart View launcher", ACTION_MAIN, SMART_VIEW, smartViewLauncher))
                }
                if (smartViewLauncher != SMART_VIEW_ACTIVITY) {
                    add(Entry("Smart View activity", ACTION_MAIN, SMART_VIEW, SMART_VIEW_ACTIVITY))
                }
                add(Entry("Samsung WFD picker", ACTION_SAMSUNG_WFD_PICKER))
            }
        } else {
            listOf(
                Entry("Cast settings", ACTION_CAST_SETTINGS),
                Entry("Wireless settings", ACTION_WIRELESS_SETTINGS),
            )
        }
}
