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
import com.example.camera.model.OpticaWatermarkStyle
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
            val modeOrder = decodeModeOrder(prefs[KEY_MODE_ORDER])
            val enabledRaw = decodeEnabledModesRaw(prefs[KEY_ENABLED_MODES])
            val (sanitizedOrder, sanitizedEnabled) = sanitizeModeOrderAndEnabled(modeOrder, enabledRaw)
            OpticaUserSettings(
                themePreference = enumOrDefault(prefs[KEY_THEME], OpticaThemePreference.DARK),
                aspectRatio = enumOrDefault(prefs[KEY_ASPECT_RATIO], OpticaAspectRatio.RATIO_4_3),
                photoResolution = enumOrDefault(prefs[KEY_PHOTO_RES], OpticaPhotoResolution.MAX),
                outputFormat = enumOrDefault(prefs[KEY_OUTPUT_FORMAT], OpticaOutputFormat.JPEG),
                videoResolution = enumOrDefault(prefs[KEY_VIDEO_RES], OpticaVideoResolution.FHD_1080P),
                showGrid = prefs[KEY_SHOW_GRID] ?: false,
                portraitApertureFStop = (prefs[KEY_PORTRAIT_FSTOP] ?: 2.8f).coerceIn(1.4f, 8.0f),
                hdrMode = enumOrDefault(prefs[KEY_HDR_MODE], OpticaHdrMode.HDR),
                modeOrder = sanitizedOrder,
                enabledModes = sanitizedEnabled,
                subjectTrackingEnabled = prefs[KEY_SUBJECT_TRACKING] ?: true,
                mirrorSelfie = prefs[KEY_MIRROR_SELFIE] ?: true,
                effectsEnabled = prefs[KEY_EFFECTS_ENABLED] ?: false,
                faceDetectionEnabled = prefs[KEY_FACE_DETECTION] ?: false,
                watermarkEnabled = prefs[KEY_WATERMARK_ENABLED] ?: false,
                watermarkStyle = enumOrDefault(prefs[KEY_WATERMARK_STYLE], OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO),
                watermarkCustomText = prefs[KEY_WATERMARK_CUSTOM_TEXT] ?: "",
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

    suspend fun setModeConfig(order: List<OpticaCameraMode>, enabled: List<OpticaCameraMode>) {
        val (sanitizedOrder, sanitizedEnabled) = sanitizeModeOrderAndEnabled(order, enabled)
        context.opticaDataStore.edit {
            it[KEY_MODE_ORDER] = sanitizedOrder.joinToString(",") { m -> m.name }
            it[KEY_ENABLED_MODES] = sanitizedEnabled.joinToString(",") { m -> m.name }
        }
    }

    suspend fun setSubjectTrackingEnabled(enabled: Boolean) {
        context.opticaDataStore.edit { it[KEY_SUBJECT_TRACKING] = enabled }
    }

    suspend fun setMirrorSelfie(enabled: Boolean) {
        context.opticaDataStore.edit { it[KEY_MIRROR_SELFIE] = enabled }
    }

    suspend fun setEffectsEnabled(enabled: Boolean) {
        context.opticaDataStore.edit { it[KEY_EFFECTS_ENABLED] = enabled }
    }

    suspend fun setFaceDetectionEnabled(enabled: Boolean) {
        context.opticaDataStore.edit { it[KEY_FACE_DETECTION] = enabled }
    }

    suspend fun setWatermarkEnabled(enabled: Boolean) {
        context.opticaDataStore.edit { it[KEY_WATERMARK_ENABLED] = enabled }
    }

    suspend fun setWatermarkStyle(style: OpticaWatermarkStyle) {
        context.opticaDataStore.edit { it[KEY_WATERMARK_STYLE] = style.name }
    }

    suspend fun setWatermarkCustomText(text: String) {
        context.opticaDataStore.edit { it[KEY_WATERMARK_CUSTOM_TEXT] = text.take(40) }
    }

    private fun decodeModeOrder(raw: String?): List<OpticaCameraMode> {
        if (raw.isNullOrBlank()) return OpticaCameraMode.DEFAULT_MODE_ORDER
        return raw.split(",")
            .mapNotNull { name -> runCatching { enumValueOf<OpticaCameraMode>(name.trim()) }.getOrNull() }
    }

    private fun decodeEnabledModesRaw(raw: String?): List<OpticaCameraMode> {
        if (raw.isNullOrBlank()) return OpticaCameraMode.DEFAULT_ENABLED_MODES
        return raw.split(",")
            .mapNotNull { name -> runCatching { enumValueOf<OpticaCameraMode>(name.trim()) }.getOrNull() }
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
        private val KEY_MODE_ORDER = stringPreferencesKey("mode_order_v2")
        private val KEY_ENABLED_MODES = stringPreferencesKey("enabled_modes_v2")
        private val KEY_SUBJECT_TRACKING = booleanPreferencesKey("subject_tracking_enabled")
        private val KEY_MIRROR_SELFIE = booleanPreferencesKey("mirror_selfie_enabled")
        private val KEY_EFFECTS_ENABLED = booleanPreferencesKey("photo_effects_enabled")
        private val KEY_FACE_DETECTION = booleanPreferencesKey("face_detection_enabled")
        private val KEY_WATERMARK_ENABLED = booleanPreferencesKey("watermark_enabled")
        private val KEY_WATERMARK_STYLE = stringPreferencesKey("watermark_style")
        private val KEY_WATERMARK_CUSTOM_TEXT = stringPreferencesKey("watermark_custom_text")

        fun sanitizeModeOrderAndEnabled(
            order: List<OpticaCameraMode>,
            enabled: List<OpticaCameraMode>,
        ): Pair<List<OpticaCameraMode>, List<OpticaCameraMode>> {
            val normalizedOrder = order.map { if (it == OpticaCameraMode.BOKEH) OpticaCameraMode.PORTRAIT else it }
            val normalizedEnabled = enabled.map { if (it == OpticaCameraMode.BOKEH) OpticaCameraMode.PORTRAIT else it }
            val fullOrder = buildList {
                normalizedOrder.forEach { if (it != OpticaCameraMode.BOKEH && it !in this) add(it) }
                OpticaCameraMode.DEFAULT_MODE_ORDER.forEach { if (it !in this) add(it) }
            }
            val enabledSet = buildSet {
                addAll(normalizedEnabled)
                addAll(OpticaCameraMode.LOCKED_MODES)
            }
            val maxTotal = OpticaCameraMode.MAX_PRIMARY_MODES + OpticaCameraMode.MAX_SECONDARY_MODES
            val sanitizedEnabled = fullOrder.filter { it in enabledSet }.take(maxTotal)
            val ensured = if (OpticaCameraMode.LOCKED_MODES.all { it in sanitizedEnabled }) {
                sanitizedEnabled
            } else {
                fullOrder.filter { it in OpticaCameraMode.LOCKED_MODES }
            }
            return fullOrder to ensured
        }
    }
}
