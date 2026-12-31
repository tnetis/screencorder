package com.screencorder.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "recording_settings",
)

/** Persists [RecordingSettings] locally (DataStore Preferences, no network). */
class SettingsRepository(context: Context) {

    private val dataStore = context.applicationContext.settingsDataStore

    val settings: Flow<RecordingSettings> = dataStore.data.map { prefs ->
        RecordingSettings(
            frameRate = prefs[KEY_FRAME_RATE].toEnum(FrameRate.FPS_30),
            videoBitrateMbps = prefs[KEY_VIDEO_BITRATE] ?: RecordingSettings.DEFAULT_VIDEO_BITRATE_MBPS,
            resolution = prefs[KEY_RESOLUTION].toEnum(ResolutionMode.FULL_HD),
            codec = prefs[KEY_CODEC].toEnum(VideoCodec.AVC),
            audioSource = prefs[KEY_AUDIO_SOURCE].toEnum(AudioSourceMode.NONE),
            audioBitrateKbps = prefs[KEY_AUDIO_BITRATE] ?: RecordingSettings.DEFAULT_AUDIO_BITRATE_KBPS,
            stopOnScreenOff = prefs[KEY_STOP_ON_SCREEN_OFF] ?: true,
            showFloatingControls = prefs[KEY_SHOW_FLOATING_CONTROLS] ?: true,
        ).sanitized()
    }

    suspend fun save(settings: RecordingSettings) {
        val s = settings.sanitized()
        dataStore.edit { prefs ->
            prefs[KEY_FRAME_RATE] = s.frameRate.name
            prefs[KEY_VIDEO_BITRATE] = s.videoBitrateMbps
            prefs[KEY_RESOLUTION] = s.resolution.name
            prefs[KEY_CODEC] = s.codec.name
            prefs[KEY_AUDIO_SOURCE] = s.audioSource.name
            prefs[KEY_AUDIO_BITRATE] = s.audioBitrateKbps
            prefs[KEY_STOP_ON_SCREEN_OFF] = s.stopOnScreenOff
            prefs[KEY_SHOW_FLOATING_CONTROLS] = s.showFloatingControls
        }
    }

    private inline fun <reified T : Enum<T>> String?.toEnum(fallback: T): T =
        if (this == null) fallback else enumValues<T>().firstOrNull { it.name == this } ?: fallback

    private companion object {
        val KEY_FRAME_RATE = stringPreferencesKey("frame_rate")
        val KEY_VIDEO_BITRATE = intPreferencesKey("video_bitrate_mbps")
        val KEY_RESOLUTION = stringPreferencesKey("resolution")
        val KEY_CODEC = stringPreferencesKey("codec")
        val KEY_AUDIO_SOURCE = stringPreferencesKey("audio_source")
        val KEY_AUDIO_BITRATE = intPreferencesKey("audio_bitrate_kbps")
        val KEY_STOP_ON_SCREEN_OFF = booleanPreferencesKey("stop_on_screen_off")
        val KEY_SHOW_FLOATING_CONTROLS = booleanPreferencesKey("show_floating_controls")
    }
}
