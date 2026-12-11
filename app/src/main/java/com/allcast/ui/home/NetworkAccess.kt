package com.allcast.ui.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.allcast.MainViewModel
import com.allcast.discovery.DiscoveryPermissions
import com.allcast.discovery.DiscoveryPermissions.has
import com.allcast.ui.theme.AllcastTheme

/**
 * What « Autoriser l’accès » does (home screen, and the onboarding's « Réseau local »): asks Android for the local
 * network and nearby Wi-Fi devices permissions ([DiscoveryPermissions.requested]) in one dialog; once Android no
 * longer shows it (asked before, denied, no rationale), opens the app's page in Android's settings. Discovery checks
 * again as soon as the user answers. [onResult] gets whether everything was granted.
 */
@Composable
fun rememberNetworkAccessRequest(vm: MainViewModel, onResult: (Boolean) -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val asked = AllcastTheme.settings.askedPermissions
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        vm.refreshDiscovery()
        onResult(result.isNotEmpty() && result.values.all { it })
    }
    return {
        val permissions = DiscoveryPermissions.requested()
        val blocked = DiscoveryPermissions.ASKED_NETWORK in asked && activity != null &&
            permissions.any { !context.has(it) && !activity.shouldShowRequestPermissionRationale(it) }
        if (permissions.isEmpty() || blocked) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        } else {
            vm.updateSettings { markAsked(DiscoveryPermissions.ASKED_NETWORK) }
            launcher.launch(permissions.toTypedArray())
        }
    }
}
