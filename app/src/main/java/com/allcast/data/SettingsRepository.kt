package com.allcast.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.allcast.model.Protocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class ThemeMode { System, Light, Dark }

/** Image quality of a screen session: Auto adapts to the Wi-Fi. */
enum class Quality { Auto, Smooth, High }

/** Highest resolution sent to a TV. */
enum class MaxResolution(val lines: Int) { P720(720), P1080(1080), P2160(2160) }

data class AppSettings(
    val theme: ThemeMode = ThemeMode.System,
    /** Colours follow the wallpaper (Material You); off, the Neutral palette. */
    val dynamicColor: Boolean = true,
    val quality: Quality = Quality.Auto,
    val maxResolution: MaxResolution = MaxResolution.P1080,
    /** The phone's sound goes to the TV with the picture. */
    val soundOnTv: Boolean = true,
    /** The phone's screen stays on during a cast. */
    val keepScreenOn: Boolean = true,
    /** When a device speaks several protocols, the first one of this list that can do the job is used. */
    val protocolOrder: List<Protocol> = Protocol.DefaultOrder,
    val haptics: Boolean = true,
    val onboardingDone: Boolean = false,
    /** Permission groups already requested once, to detect a permanent denial. */
    val askedPermissions: Set<String> = emptySet(),
)

private val Context.store: DataStore<Preferences> by preferencesDataStore("settings")

open class SettingsRepository(private val context: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val dynamic = booleanPreferencesKey("dynamic_color")
        val quality = stringPreferencesKey("quality")
        val resolution = stringPreferencesKey("max_resolution")
        val sound = booleanPreferencesKey("sound_on_tv")
        val awake = booleanPreferencesKey("keep_screen_on")
        val order = stringPreferencesKey("protocol_order")
        val haptics = booleanPreferencesKey("haptics")
        val onboarding = booleanPreferencesKey("onboarding_done")
        val asked = stringSetPreferencesKey("asked_permissions")
    }

    open val settings: Flow<AppSettings> = context.store.data.map { p ->
        val d = AppSettings()
        AppSettings(
            theme = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.theme,
            dynamicColor = p[K.dynamic] ?: d.dynamicColor,
            quality = p[K.quality]?.let { runCatching { Quality.valueOf(it) }.getOrNull() } ?: d.quality,
            maxResolution = p[K.resolution]?.let { runCatching { MaxResolution.valueOf(it) }.getOrNull() } ?: d.maxResolution,
            soundOnTv = p[K.sound] ?: d.soundOnTv,
            keepScreenOn = p[K.awake] ?: d.keepScreenOn,
            protocolOrder = p[K.order]?.let(::parseOrder) ?: d.protocolOrder,
            haptics = p[K.haptics] ?: d.haptics,
            onboardingDone = p[K.onboarding] ?: d.onboardingDone,
            askedPermissions = p[K.asked] ?: d.askedPermissions,
        )
    }

    suspend fun setTheme(v: ThemeMode) = context.store.edit { it[K.theme] = v.name }
    suspend fun setDynamicColor(v: Boolean) = context.store.edit { it[K.dynamic] = v }
    suspend fun setQuality(v: Quality) = context.store.edit { it[K.quality] = v.name }
    suspend fun setMaxResolution(v: MaxResolution) = context.store.edit { it[K.resolution] = v.name }
    suspend fun setSoundOnTv(v: Boolean) = context.store.edit { it[K.sound] = v }
    suspend fun setKeepScreenOn(v: Boolean) = context.store.edit { it[K.awake] = v }
    suspend fun setProtocolOrder(v: List<Protocol>) = context.store.edit { it[K.order] = v.joinToString(",") { p -> p.name } }
    suspend fun setHaptics(v: Boolean) = context.store.edit { it[K.haptics] = v }
    suspend fun setOnboardingDone(done: Boolean = true) = context.store.edit { it[K.onboarding] = done }
    suspend fun markAsked(group: String) = context.store.edit { it[K.asked] = (it[K.asked] ?: emptySet()) + group }

    companion object {
        /** A stored order, completed with protocols it lacks (added by a later version) in their default place. */
        fun parseOrder(raw: String): List<Protocol> {
            val read = raw.split(',').mapNotNull { n -> Protocol.entries.firstOrNull { it.name == n } }.distinct()
            return read + Protocol.DefaultOrder.filter { it !in read }
        }
    }
}
