package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ai.NarrationTone
import com.example.ai.PocketSpeedProfile
import com.example.ai.TonePolicy
import com.example.ui.theme.ReadingTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.cadenceDataStore by preferencesDataStore(name = "cadence_preferences")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val THEME = stringPreferencesKey("theme")
        val FONT_SIZE_SP = floatPreferencesKey("font_size_sp")
        val LINE_HEIGHT_MULT = floatPreferencesKey("line_height_mult")
        val MARGIN_DP = floatPreferencesKey("margin_dp")
        val VOICE_MODE = stringPreferencesKey("voice_mode")
        val GEMINI_VOICE = stringPreferencesKey("gemini_voice")
        val KOKORO_VOICE = stringPreferencesKey("kokoro_voice")
        val OFFLINE_NEURAL_ENGINE = stringPreferencesKey("offline_neural_engine")
        val POCKET_VOICE = stringPreferencesKey("pocket_voice")
        val POCKET_SPEED_PROFILE = stringPreferencesKey("pocket_speed_profile")
        val KITTEN_VOICE = stringPreferencesKey("kitten_voice")
        val SPEED = floatPreferencesKey("speed_mult")
        val EXPRESSIVENESS = stringPreferencesKey("expressiveness")
        val PROSODY_LENS = booleanPreferencesKey("prosody_lens")
        val AUTO_SCROLL = booleanPreferencesKey("auto_scroll")
        val SINGLE_PASS_LIVE_PROSODY = booleanPreferencesKey("single_pass_live_prosody")
        val ALLOW_ANDROID_TTS_FALLBACK = booleanPreferencesKey("allow_android_tts_fallback")
        val AUTO_PROCESS_KOKORO_ON_IMPORT = booleanPreferencesKey("auto_process_kokoro_on_import")
        val ENABLED_TONES = stringSetPreferencesKey("enabled_tones")
    }

    val preferences: Flow<ReaderPreferences> = context.cadenceDataStore.data.map { prefs ->
        ReaderPreferences(
            theme = prefs[Keys.THEME]?.let { name ->
                runCatching { ReadingTheme.valueOf(name) }.getOrNull()
            } ?: ReadingTheme.PAPER,
            fontSizeSp = prefs[Keys.FONT_SIZE_SP] ?: 18.5f,
            lineHeightMultiplier = prefs[Keys.LINE_HEIGHT_MULT] ?: 1.68f,
            horizontalMarginDp = prefs[Keys.MARGIN_DP] ?: 22f,
            voiceMode = prefs[Keys.VOICE_MODE]?.let { name ->
                runCatching { VoiceMode.valueOf(name) }.getOrNull()
            } ?: VoiceMode.HYBRID_AI,
            geminiVoice = prefs[Keys.GEMINI_VOICE]?.let { name ->
                runCatching { GeminiVoicePersona.valueOf(name) }.getOrNull()
            } ?: GeminiVoicePersona.KORE,
            kokoroVoice = prefs[Keys.KOKORO_VOICE]?.let { name ->
                runCatching { KokoroVoicePersona.valueOf(name) }.getOrNull()
            } ?: KokoroVoicePersona.HEART,
            offlineNeuralEngine = prefs[Keys.OFFLINE_NEURAL_ENGINE]?.let { name ->
                runCatching { OfflineNeuralEngine.valueOf(name) }.getOrNull()
            } ?: OfflineNeuralEngine.KOKORO,
            pocketVoice = prefs[Keys.POCKET_VOICE]?.let { name ->
                runCatching { PocketVoicePersona.valueOf(name) }.getOrNull()
            } ?: PocketVoicePersona.BRIA,
            pocketSpeedProfile = prefs[Keys.POCKET_SPEED_PROFILE]?.let { name ->
                runCatching { PocketSpeedProfile.valueOf(name) }.getOrNull()
            } ?: PocketSpeedProfile.AUTO,
            kittenVoice = prefs[Keys.KITTEN_VOICE]?.let { name ->
                runCatching { KittenVoicePersona.valueOf(name) }.getOrNull()
            } ?: KittenVoicePersona.BELLA,
            speedMultiplier = (prefs[Keys.SPEED] ?: 1.0f).coerceIn(0.75f, 2.0f),
            expressiveness = prefs[Keys.EXPRESSIVENESS]?.let { name ->
                runCatching { ExpressivenessLevel.valueOf(name) }.getOrNull()
            } ?: ExpressivenessLevel.BALANCED,
            prosodyLensEnabled = prefs[Keys.PROSODY_LENS] ?: true,
            autoScrollEnabled = prefs[Keys.AUTO_SCROLL] ?: true,
            singlePassLiveProsody = prefs[Keys.SINGLE_PASS_LIVE_PROSODY] ?: true,
            allowAndroidTtsFallback = prefs[Keys.ALLOW_ANDROID_TTS_FALLBACK] ?: false,
            autoProcessWithKokoroOnImport = prefs[Keys.AUTO_PROCESS_KOKORO_ON_IMPORT] ?: true,
            enabledTones = prefs[Keys.ENABLED_TONES]?.let { TonePolicy.normalizeEnabled(it) }
                ?: NarrationTone.defaultEnabledLabels
        )
    }

    suspend fun setTheme(theme: ReadingTheme) {
        context.cadenceDataStore.edit { it[Keys.THEME] = theme.name }
    }

    suspend fun setFontSize(sizeSp: Float) {
        context.cadenceDataStore.edit { it[Keys.FONT_SIZE_SP] = sizeSp.coerceIn(14f, 28f) }
    }

    suspend fun setLineHeight(multiplier: Float) {
        context.cadenceDataStore.edit { it[Keys.LINE_HEIGHT_MULT] = multiplier.coerceIn(1.35f, 2.1f) }
    }

    suspend fun setMargin(marginDp: Float) {
        context.cadenceDataStore.edit { it[Keys.MARGIN_DP] = marginDp.coerceIn(12f, 40f) }
    }

    suspend fun setVoiceMode(mode: VoiceMode) {
        context.cadenceDataStore.edit { it[Keys.VOICE_MODE] = mode.name }
    }

    suspend fun setGeminiVoice(persona: GeminiVoicePersona) {
        context.cadenceDataStore.edit { it[Keys.GEMINI_VOICE] = persona.name }
    }

    suspend fun setKokoroVoice(persona: KokoroVoicePersona) {
        context.cadenceDataStore.edit { it[Keys.KOKORO_VOICE] = persona.name }
    }

    suspend fun setOfflineNeuralEngine(engine: OfflineNeuralEngine) {
        context.cadenceDataStore.edit { it[Keys.OFFLINE_NEURAL_ENGINE] = engine.name }
    }

    suspend fun setPocketVoice(persona: PocketVoicePersona) {
        context.cadenceDataStore.edit { it[Keys.POCKET_VOICE] = persona.name }
    }

    suspend fun setPocketSpeedProfile(profile: PocketSpeedProfile) {
        context.cadenceDataStore.edit { it[Keys.POCKET_SPEED_PROFILE] = profile.name }
    }

    suspend fun setKittenVoice(persona: KittenVoicePersona) {
        context.cadenceDataStore.edit { it[Keys.KITTEN_VOICE] = persona.name }
    }

    suspend fun setSpeed(speed: Float) {
        context.cadenceDataStore.edit { it[Keys.SPEED] = speed.coerceIn(0.75f, 2.0f) }
    }

    suspend fun setExpressiveness(level: ExpressivenessLevel) {
        context.cadenceDataStore.edit { it[Keys.EXPRESSIVENESS] = level.name }
    }

    suspend fun setProsodyLens(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.PROSODY_LENS] = enabled }
    }

    suspend fun setAutoScroll(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.AUTO_SCROLL] = enabled }
    }

    suspend fun setSinglePassLiveProsody(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.SINGLE_PASS_LIVE_PROSODY] = enabled }
    }

    suspend fun setAllowAndroidTtsFallback(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.ALLOW_ANDROID_TTS_FALLBACK] = enabled }
    }

    suspend fun setAutoProcessWithKokoroOnImport(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.AUTO_PROCESS_KOKORO_ON_IMPORT] = enabled }
    }

    suspend fun toggleTone(tone: NarrationTone) {
        context.cadenceDataStore.edit { prefs ->
            val current = prefs[Keys.ENABLED_TONES] ?: NarrationTone.defaultEnabledLabels
            prefs[Keys.ENABLED_TONES] = TonePolicy.toggleTone(current, tone)
        }
    }
}
