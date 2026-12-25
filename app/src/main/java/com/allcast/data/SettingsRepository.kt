package com.allcast.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class ThemeMode { System, Light, Dark }

/** Image quality of a screen session: Auto adapts to the Wi-Fi. */
enum class Quality { Auto, Smooth, High, Max }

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
    /**
     * « Synchro du son »: the sound moved against the picture on the TV, in ms (−300 sooner to +300 later, by 20;
     * cast/SoundControl.kt). An app setting, the same for every TV (Allcast keeps nothing per device).
     */
    val soundSyncMs: Int = 0,
    /** The phone's screen stays on during a cast. */
    val keepScreenOn: Boolean = true,
    /**
     * While the screen is mirrored, a photo (or a video) a gallery app shows between black bars fills the TV
     * (capture/PhotoFrame.kt); needs usage access, to know the gallery is in front.
     */
    val galleryFullscreen: Boolean = true,
    /**
     * « Private apps »: the packages the TV never shows during a whole-screen cast (a card instead, capture/TvCardArt.kt);
     * an app preference, kept on this phone only. Needs usage access, to know which app is in front.
     */
    val privateApps: Set<String> = emptySet(),
    val haptics: Boolean = true,
    val onboardingDone: Boolean = false,
    /** Permission groups already requested once, to detect a permanent denial. */
    val askedPermissions: Set<String> = emptySet(),
)

/** A damaged file (a storage fault) is replaced by the defaults, rather than the app failing at every launch. */
private val Context.store: DataStore<Preferences> by preferencesDataStore(
    "settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The app's settings. A « protocol_order » value stored by an earlier version (when the order was a setting) is
 * ignored: the protocol is now chosen by a fixed ranking (model/Device.kt).
 */
open class SettingsRepository(private val context: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val dynamic = booleanPreferencesKey("dynamic_color")
        val quality = stringPreferencesKey("quality")
        val resolution = stringPreferencesKey("max_resolution")
        val sound = booleanPreferencesKey("sound_on_tv")
        val sync = intPreferencesKey("sound_sync_ms")
        val awake = booleanPreferencesKey("keep_screen_on")
        val gallery = booleanPreferencesKey("gallery_fullscreen")
        val privateApps = stringSetPreferencesKey("private_apps")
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
            soundSyncMs = p[K.sync]?.let { com.allcast.cast.SoundSync.clamp(it) } ?: d.soundSyncMs,
            keepScreenOn = p[K.awake] ?: d.keepScreenOn,
            galleryFullscreen = p[K.gallery] ?: d.galleryFullscreen,
            privateApps = p[K.privateApps] ?: d.privateApps,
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
    suspend fun setSoundSyncMs(v: Int) = context.store.edit { it[K.sync] = com.allcast.cast.SoundSync.clamp(v) }
    suspend fun setKeepScreenOn(v: Boolean) = context.store.edit { it[K.awake] = v }
    suspend fun setGalleryFullscreen(v: Boolean) = context.store.edit { it[K.gallery] = v }
    suspend fun setPrivateApps(v: Set<String>) = context.store.edit { it[K.privateApps] = v }

    /** Marks [pkg] private or not, from the list as stored (two quick switches never undo each other). */
    suspend fun setPrivateApp(pkg: String, private: Boolean) = context.store.edit {
        val now = it[K.privateApps] ?: emptySet()
        it[K.privateApps] = if (private) now + pkg else now - pkg
    }
    suspend fun setHaptics(v: Boolean) = context.store.edit { it[K.haptics] = v }
    suspend fun setOnboardingDone(done: Boolean = true) = context.store.edit { it[K.onboarding] = done }
    suspend fun markAsked(group: String) = context.store.edit { it[K.asked] = (it[K.asked] ?: emptySet()) + group }
}
