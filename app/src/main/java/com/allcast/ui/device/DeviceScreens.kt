package com.allcast.ui.device

import androidx.compose.runtime.Composable
import com.allcast.MainViewModel
import com.allcast.model.Device

/** Écran tab of a device. Placeholder until built. */
@Composable
fun DeviceScreenTab(vm: MainViewModel, device: Device) {}

/** Connexion en cours. Placeholder until built. */
@Composable
fun ConnectingScreen(vm: MainViewModel, id: String) {}

/** Code AirPlay. Placeholder until built. */
@Composable
fun PinScreen(vm: MainViewModel, id: String) {}

/** Session active, infos techniques, connexion perdue, contenu protégé. Placeholder until built. */
@Composable
fun SessionScreen(vm: MainViewModel) {}
