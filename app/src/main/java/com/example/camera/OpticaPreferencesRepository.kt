package com.example.camera

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaHdrMode
import com.example.camera.model.OpticaOutputFormat
import com.example.camera.model.OpticaPhotoResolution
import com.example.camera.model.OpticaThemePreference
import com.example.camera.model.OpticaUserSettings
import com.example.camera.model.OpticaVideoResolution
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.opticaDataStore: DataStore<Preferences> by preferencesDataStore(name = "optica_user_settings")

class OpticaPreferencesRepository(private val context: Context) {

    val settingsFlow: Flow<OpticaUserSettings> = context.opticaDataStore.data
        .catch { ex ->
            if (ex is IOException) emit(emptyPreferences()) else throw ex
        }
        .map { prefs ->
            OpticaUserSettings(
                themePreference = enumOrDefault(prefs[KEY_THEME], OpticaThemePreference.DARK),
                aspectRatio = enumOrDefault(prefs[KEY_ASPECT_RATIO], OpticaAspectRatio.RATIO_4_3),
                photoResolution = enumOrDefault(prefs[KEY_PHOTO_RES], OpticaPhotoResolution.MAX),
                outputFormat = enumOrDefault(prefs[KEY_OUTPUT_FORMAT], OpticaOutputFormat.JPEG),
                videoResolution = enumOrDefault(prefs[KEY_VIDEO_RES], OpticaVideoResolution.FHD_1080P),
                showGrid = prefs[KEY_SHOW_GRID] ?: false,
                portraitApertureFStop = (prefs[KEY_PORTRAIT_FSTOP] ?: 2.8f).coerceIn(1.4f, 8.0f),
                hdrMode = enumOrDefault(prefs[KEY_HDR_MODE], OpticaHdrMode.HDR),
                enabledModes = decodeEnabledModes(prefs[KEY_ENABLED_MODES]),
            )
        }

    suspend fun setThemePreference(value: OpticaThemePreference) {
        context.opticaDataStore.edit { it[KEY_THEME] = value.name }
    }

    suspend fun setAspectRatio(value: OpticaAspectRatio) {
        context.opticaDataStore.edit { it[KEY_ASPECT_RATIO] = value.name }
    }

    suspend fun setPhotoResolution(value: OpticaPhotoResolution) {
        context.opticaDataStore.edit { it[KEY_PHOTO_RES] = value.name }
    }

    suspend fun setOutputFormat(value: OpticaOutputFormat) {
        context.opticaDataStore.edit { it[KEY_OUTPUT_FORMAT] = value.name }
    }

    suspend fun setVideoResolution(value: OpticaVideoResolution) {
        context.opticaDataStore.edit { it[KEY_VIDEO_RES] = value.name }
    }

    suspend fun setShowGrid(show: Boolean) {
        context.opticaDataStore.edit { it[KEY_SHOW_GRID] = show }
    }

    suspend fun setPortraitAperture(fStop: Float) {
        context.opticaDataStore.edit { it[KEY_PORTRAIT_FSTOP] = fStop.coerceIn(1.4f, 8.0f) }
    }

    suspend fun setHdrMode(mode: OpticaHdrMode) {
        context.opticaDataStore.edit { it[KEY_HDR_MODE] = mode.name }
    }

    suspend fun setEnabledModes(modes: List<OpticaCameraMode>) {
        val sanitized = sanitizeEnabledModes(modes)
        context.opticaDataStore.edit { it[KEY_ENABLED_MODES] = sanitized.joinToString(",") { m -> m.name } }
    }

    private fun decodeEnabledModes(raw: String?): List<OpticaCameraMode> {
        if (raw.isNullOrBlank()) return OpticaCameraMode.DEFAULT_MINIMAL_MODES
        val parsed = raw.split(",")
            .mapNotNull { name -> runCatching { enumValueOf<OpticaCameraMode>(name.trim()) }.getOrNull() }
        return sanitizeEnabledModes(parsed)
    }

    private fun sanitizeEnabledModes(modes: List<OpticaCameraMode>): List<OpticaCameraMode> {
        val ordered = OpticaCameraMode.entries.filter { it in modes || it == OpticaCameraMode.PHOTO }
        return if (ordered.size >= 2) ordered else OpticaCameraMode.DEFAULT_MINIMAL_MODES
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(raw: String?, fallback: T): T {
        if (raw.isNullOrBlank()) return fallback
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }

    companion object {
        private val KEY_THEME = stringPreferencesKey("theme_preference")
        private val KEY_ASPECT_RATIO = stringPreferencesKey("aspect_ratio")
        private val KEY_PHOTO_RES = stringPreferencesKey("photo_resolution")
        private val KEY_OUTPUT_FORMAT = stringPreferencesKey("output_format")
        private val KEY_VIDEO_RES = stringPreferencesKey("video_resolution")
        private val KEY_SHOW_GRID = booleanPreferencesKey("show_grid")
        private val KEY_PORTRAIT_FSTOP = floatPreferencesKey("portrait_fstop")
        private val KEY_HDR_MODE = stringPreferencesKey("hdr_mode")
        private val KEY_ENABLED_MODES = stringPreferencesKey("enabled_modes")
    }
}
