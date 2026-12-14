package com.jirocap.app.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.LlmProviderType
import com.jirocap.app.data.local.TtsEngineType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.jiroDataStore by preferencesDataStore(name = "jirocap_settings")

data class AppSettings(
    val geminiKeysRaw: String = "",
    val geminiTextModel: String = "gemini-2.5-flash",
    val geminiFallbackModel: String = "gemini-2.0-flash",
    val geminiTtsModel: String = "gemini-2.5-flash-preview-tts",
    val deepSeekApiKey: String = "",
    val openRouterApiKey: String = "",
    val openRouterModel: String = "google/gemini-2.5-flash",
    val groqApiKey: String = "",
    val preferredLlmProvider: String = LlmProviderType.GEMINI.id,
    val voxCpmEndpointUrl: String = "",
    val voxCpmTimesteps: Int = 14,
    val defaultTtsEngine: String = TtsEngineType.EDGE_TTS.id,
    val darkTheme: Boolean = true,
    val uiLanguage: String = "MY", // MY | EN
    val defaultExportResolution: String = ExportResolution.HD_720P.id,
    val defaultFairUseKeepPercent: Int = 55
) {
    fun geminiKeyList(): List<String> =
        geminiKeysRaw
            .split("\n", ",", ";")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(20)
}

class SettingsStore(private val context: Context) {
    private object Keys {
        val GEMINI_KEYS = stringPreferencesKey("gemini_keys_raw")
        val GEMINI_TEXT_MODEL = stringPreferencesKey("gemini_text_model")
        val GEMINI_FALLBACK_MODEL = stringPreferencesKey("gemini_fallback_model")
        val GEMINI_TTS_MODEL = stringPreferencesKey("gemini_tts_model")
        val DEEPSEEK_KEY = stringPreferencesKey("deepseek_api_key")
        val OPENROUTER_KEY = stringPreferencesKey("openrouter_api_key")
        val OPENROUTER_MODEL = stringPreferencesKey("openrouter_model")
        val GROQ_KEY = stringPreferencesKey("groq_api_key")
        val LLM_PROVIDER = stringPreferencesKey("preferred_llm_provider")
        val VOXCPM_URL = stringPreferencesKey("voxcpm_endpoint_url")
        val VOXCPM_STEPS = intPreferencesKey("voxcpm_timesteps")
        val DEFAULT_TTS = stringPreferencesKey("default_tts_engine")
        val DARK_THEME = booleanPreferencesKey("dark_theme")
        val UI_LANG = stringPreferencesKey("ui_language")
        val EXPORT_RES = stringPreferencesKey("default_export_resolution")
        val FAIRUSE_KEEP = intPreferencesKey("default_fairuse_keep_percent")
    }

    val settingsFlow: Flow<AppSettings> = context.jiroDataStore.data.map { p ->
        AppSettings(
            geminiKeysRaw = p[Keys.GEMINI_KEYS].orEmpty(),
            geminiTextModel = p[Keys.GEMINI_TEXT_MODEL] ?: "gemini-2.5-flash",
            geminiFallbackModel = p[Keys.GEMINI_FALLBACK_MODEL] ?: "gemini-2.0-flash",
            geminiTtsModel = p[Keys.GEMINI_TTS_MODEL] ?: "gemini-2.5-flash-preview-tts",
            deepSeekApiKey = p[Keys.DEEPSEEK_KEY].orEmpty(),
            openRouterApiKey = p[Keys.OPENROUTER_KEY].orEmpty(),
            openRouterModel = p[Keys.OPENROUTER_MODEL] ?: "google/gemini-2.5-flash",
            groqApiKey = p[Keys.GROQ_KEY].orEmpty(),
            preferredLlmProvider = p[Keys.LLM_PROVIDER] ?: LlmProviderType.GEMINI.id,
            voxCpmEndpointUrl = p[Keys.VOXCPM_URL].orEmpty(),
            voxCpmTimesteps = p[Keys.VOXCPM_STEPS] ?: 14,
            defaultTtsEngine = p[Keys.DEFAULT_TTS] ?: TtsEngineType.EDGE_TTS.id,
            darkTheme = p[Keys.DARK_THEME] ?: true,
            uiLanguage = p[Keys.UI_LANG] ?: "MY",
            defaultExportResolution = p[Keys.EXPORT_RES] ?: ExportResolution.HD_720P.id,
            defaultFairUseKeepPercent = p[Keys.FAIRUSE_KEEP] ?: 55
        )
    }

    suspend fun getSnapshot(): AppSettings = settingsFlow.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(getSnapshot())
        context.jiroDataStore.edit { p ->
            p[Keys.GEMINI_KEYS] = next.geminiKeysRaw
            p[Keys.GEMINI_TEXT_MODEL] = next.geminiTextModel
            p[Keys.GEMINI_FALLBACK_MODEL] = next.geminiFallbackModel
            p[Keys.GEMINI_TTS_MODEL] = next.geminiTtsModel
            p[Keys.DEEPSEEK_KEY] = next.deepSeekApiKey
            p[Keys.OPENROUTER_KEY] = next.openRouterApiKey
            p[Keys.OPENROUTER_MODEL] = next.openRouterModel
            p[Keys.GROQ_KEY] = next.groqApiKey
            p[Keys.LLM_PROVIDER] = next.preferredLlmProvider
            p[Keys.VOXCPM_URL] = next.voxCpmEndpointUrl
            p[Keys.VOXCPM_STEPS] = next.voxCpmTimesteps
            p[Keys.DEFAULT_TTS] = next.defaultTtsEngine
            p[Keys.DARK_THEME] = next.darkTheme
            p[Keys.UI_LANG] = next.uiLanguage
            p[Keys.EXPORT_RES] = next.defaultExportResolution
            p[Keys.FAIRUSE_KEEP] = next.defaultFairUseKeepPercent.coerceIn(25, 100)
        }
    }
}
