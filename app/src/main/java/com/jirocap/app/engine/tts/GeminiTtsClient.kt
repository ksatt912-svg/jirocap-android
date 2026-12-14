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
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * Gemini Native TTS client targeting generateContent AUDIO modality
 * (`gemini-2.5-flash-preview-tts` / `gemini-2.5-pro-preview-tts`),
 * with automatic key rotation on HTTP 429 / 401 / 403 across all configured Gemini keys.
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
        val payloadJson = gson.toJson(payload)

        var lastErr: Throwable? = null
        val maxAttempts = keys.size.coerceAtLeast(1)
        repeat(maxAttempts) { attempt ->
            val key = ApiKeyRotator.pickNextKey(keys) ?: keys[attempt % keys.size]
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
            val req = Request.Builder()
                .url(url)
                .post(payloadJson.toRequestBody(jsonMedia))
                .build()

            try {
                HttpClientProvider.longRunning.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        when (resp.code) {
                            429 -> {
                                ApiKeyRotator.markRateLimited(key)
                                DiagnosticsLogger.warn("GeminiTTS", "Key rate-limited (429), rotating")
                            }
                            401, 403 -> {
                                ApiKeyRotator.markInvalid(key)
                                DiagnosticsLogger.warn("GeminiTTS", "Key rejected (${resp.code}), rotating")
                            }
                        }
                        throw IllegalStateException("Gemini TTS HTTP ${resp.code}: ${body.take(220)}")
                    }
                    val rootEl = JsonParser.parseString(body)
                    val root = rootEl.takeIf { it.isJsonObject }?.asJsonObject
                        ?: throw IllegalStateException("Gemini TTS returned non-object JSON")
                    val candidates = root.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: throw IllegalStateException("Gemini TTS candidates missing")
                    val firstCand = candidates.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: throw IllegalStateException("Gemini TTS candidates empty")
                    val parts = firstCand.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: throw IllegalStateException("Gemini TTS content parts missing")
                    val inline = parts.firstOrNull {
                        it.isJsonObject && it.asJsonObject.get("inlineData")?.isJsonObject == true
                    }?.asJsonObject?.get("inlineData")?.asJsonObject
                        ?: throw IllegalStateException("Gemini TTS returned no inlineData audio")
                    val b64 = inline.get("data")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: throw IllegalStateException("Gemini TTS inlineData missing data")
                    val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                    outputWav.parentFile?.mkdirs()
                    // Gemini TTS returns 24kHz 16-bit mono PCM (L16)
                    AudioPcmDsp.writePcmBytesAsWav(pcmBytes, outputWav, sampleRate = 24_000, channels = 1)
                    return@withContext outputWav
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                if (attempt + 1 < maxAttempts) {
                    delay(350L)
                }
            }
        }
        throw IllegalStateException("Gemini TTS failed across $maxAttempts key(s): ${lastErr?.message}", lastErr)
    }
}
