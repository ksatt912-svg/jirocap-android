package com.jirocap.app.engine.tts

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.ApiKeyRotator
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.engine.audio.AudioPcmDsp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * Gemini Native TTS client targeting generateContent AUDIO modality
 * (`gemini-2.5-flash-preview-tts` / `gemini-2.5-pro-preview-tts`), reusing configured Gemini keys.
 */
object GeminiTtsClient {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun synthesizeToWav(
        text: String,
        voiceName: String = "Kore",
        voiceInstruction: String = "Read the following Myanmar narration naturally with a steady, clear storyteller pace. Do not add, omit, or translate words:",
        settings: AppSettings,
        outputWav: File
    ): File = withContext(Dispatchers.IO) {
        val keys = settings.geminiKeyList()
        require(keys.isNotEmpty()) { "Gemini TTS အတွက် Gemini API Key လိုပါသည်။" }
        val model = settings.geminiTtsModel.ifBlank { "gemini-2.5-flash-preview-tts" }
        val key = ApiKeyRotator.pickNextKey(keys) ?: keys.first()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", "$voiceInstruction\n$text") })
                    })
                })
            })
            add("generationConfig", JsonObject().apply {
                add("responseModalities", JsonArray().apply { add("AUDIO") })
                add("speechConfig", JsonObject().apply {
                    add("voiceConfig", JsonObject().apply {
                        add("prebuiltVoiceConfig", JsonObject().apply {
                            addProperty("voiceName", voiceName.ifBlank { "Kore" })
                        })
                    })
                })
            })
        }

        val req = Request.Builder()
            .url(url)
            .post(gson.toJson(payload).toRequestBody(jsonMedia))
            .build()

        HttpClientProvider.longRunning.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 429) ApiKeyRotator.markRateLimited(key)
                throw IllegalStateException("Gemini TTS HTTP ${resp.code}: ${body.take(220)}")
            }
            val root = JsonParser.parseString(body).asJsonObject
            val parts = root.getAsJsonArray("candidates")[0].asJsonObject
                .getAsJsonObject("content")
                .getAsJsonArray("parts")
            val inline = parts.firstOrNull { it.asJsonObject.has("inlineData") }
                ?.asJsonObject?.getAsJsonObject("inlineData")
                ?: throw IllegalStateException("Gemini TTS returned no inlineData audio")
            val b64 = inline.get("data").asString
            val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
            outputWav.parentFile?.mkdirs()
            // Gemini TTS returns 24kHz 16-bit mono PCM (L16)
            AudioPcmDsp.writePcmBytesAsWav(pcmBytes, outputWav, sampleRate = 24_000, channels = 1)
            outputWav
        }
    }
}
