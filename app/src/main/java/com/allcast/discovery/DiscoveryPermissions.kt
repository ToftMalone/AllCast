package com.allcast.discovery

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * The permissions discovery depends on, per Android version (docs/research/android-platform.md §6, discovery.md §5):
 * - local network (mDNS, HTTP to the TVs): Android 17's ACCESS_LOCAL_NETWORK; nothing to grant before;
 * - Wi-Fi Direct scans (Miracast screens): NEARBY_WIFI_DEVICES (`neverForLocation`) from Android 13;
 *   ACCESS_FINE_LOCATION on Android 12/12L, used only when the user granted it in Android's settings: Allcast never
 *   asks for the location. The approximate location alone (ACCESS_COARSE_LOCATION, declared with it as Android 12+
 *   wants) is not enough: the home screen's notice asks for the precise one.
 * The onboarding's « Réseau local » row and the home screen's « Autoriser l’accès » ask for [requested] together (one
 * dialog: they share the Nearby devices group).
 */
object DiscoveryPermissions {
    const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Group recorded in AppSettings.askedPermissions once [requested] was asked. */
    const val ASKED_NETWORK = "local_network"

    /** What « Réseau local » asks for: local network access (17+) and nearby Wi-Fi devices (13+). */
    fun requested(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 37) add(ACCESS_LOCAL_NETWORK)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }

    /**
     * Local network access: always before Android 17; from 17, the permission, unless this build of Android does not
     * define it (it ships behind a feature flag): then it is not enforced either.
     */
    fun localNetwork(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 37) return true
        if (context.has(ACCESS_LOCAL_NETWORK)) return true
        return runCatching { context.packageManager.getPermissionInfo(ACCESS_LOCAL_NETWORK, 0) }.isFailure
    }

    fun wifiDirect(context: Context): WifiDirectAccess = when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) -> WifiDirectAccess.Unsupported
        Build.VERSION.SDK_INT >= 33 ->
            if (context.has(Manifest.permission.NEARBY_WIFI_DEVICES)) WifiDirectAccess.Available else WifiDirectAccess.NeedsNearbyPermission
        else -> if (context.has(Manifest.permission.ACCESS_FINE_LOCATION)) WifiDirectAccess.Available else WifiDirectAccess.NeedsLocation
    }

    /** The location permission, which lets Android show the Wi-Fi network's name. Never asked by Allcast. */
    fun location(context: Context): Boolean = context.has(Manifest.permission.ACCESS_FINE_LOCATION)

    fun Context.has(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}
