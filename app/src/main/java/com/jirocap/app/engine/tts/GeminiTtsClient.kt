package com.jirocap.app.engine.tts

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.ApiKeyRotator
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.engine.ai.HttpFailureKind
import com.jirocap.app.engine.ai.HttpStatusException
import com.jirocap.app.engine.ai.LlmTranslationEngine
import com.jirocap.app.engine.ai.NetworkRetryPolicy
import com.jirocap.app.engine.audio.AudioPcmDsp
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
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
 * (`gemini-3.8-flash-tts` / `gemini-2.5-flash-preview-tts` / `gemini-2.5-pro-preview-tts`),
 * with automatic key rotation, transient socket/429/5xx backoff, pool eviction,
 * lenient JSON parsing, and atomic WAV output writes.
 */
object GeminiTtsClient {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun executeOkHttp(request: Request, preferHttp11: Boolean): Pair<Int, String> {
        val client = HttpClientProvider.clientForAttempt(preferHttp11 = preferHttp11, longRunningCall = true)
        client.newCall(request).execute().use { resp ->
            return resp.code to resp.body?.string().orEmpty()
        }
    }

    suspend fun synthesizeToWav(
        text: String,
        voiceName: String = "Kore",
        voiceInstruction: String = "Read the following Myanmar narration naturally with a steady, clear storyteller pace. Do not add, omit, or translate words:",
        settings: AppSettings,
        outputWav: File
    ): File = withContext(Dispatchers.IO) {
        synthesizeToWavInternal(
            text = text,
            voiceName = voiceName,
            voiceInstruction = voiceInstruction,
            settings = settings,
            outputWav = outputWav
        )
    }

    internal suspend fun synthesizeToWavInternal(
        text: String,
        voiceName: String = "Kore",
        voiceInstruction: String = "Read the following Myanmar narration naturally with a steady, clear storyteller pace. Do not add, omit, or translate words:",
        settings: AppSettings,
        outputWav: File,
        httpExecutor: suspend (Request, Boolean) -> Pair<Int, String> = ::executeOkHttp,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        nowMsFn: () -> Long = { System.currentTimeMillis() }
    ): File {
        val keys = settings.geminiKeyList()
        require(keys.isNotEmpty()) { "Gemini TTS အတွက် Gemini API Key လိုပါသည်။" }
        // Voice/model lock: selected model only, no model fallback chain.
        val models = listOf(settings.geminiTtsModel.trim()).filter { it.isNotBlank() }
        require(models.isNotEmpty()) { "Gemini TTS model မရွေးထားပါ။" }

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
        var preferHttp11 = false

        for (model in models) {
            val triedKeys = LinkedHashSet<String>()
            var quotaZeroHits = 0
            val maxAttempts = maxOf(keys.size, 3)

            for (attempt in 0 until maxAttempts) {
                TaskPauseController.awaitIfPaused()
                if (triedKeys.size >= keys.size) {
                    triedKeys.clear()
                }
                val waitMs = ApiKeyRotator.earliestWaitMs(
                    keys = keys,
                    model = model,
                    excludeKeys = triedKeys,
                    nowMs = nowMsFn()
                )
                if (waitMs in 1L..5_000L) {
                    delayFn(waitMs)
                }

                val key = ApiKeyRotator.pickNextKey(keys, model = model, excludeKeys = triedKeys, nowMs = nowMsFn())
                    ?: keys[attempt % keys.size]
                triedKeys.add(key)

                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
                val req = Request.Builder()
                    .url(url)
                    .post(payloadJson.toRequestBody(jsonMedia))
                    .build()

                try {
                    val (code, body) = httpExecutor(req, preferHttp11)
                    if (code !in 200..299) {
                        when (code) {
                            429 -> {
                                if (ApiKeyRotator.isQuotaZeroError(body)) {
                                    ApiKeyRotator.markRateLimited(key, model = model, cooldownMs = 1_800_000L, nowMs = nowMsFn())
                                    quotaZeroHits++
                                    DiagnosticsLogger.warn("GeminiTTS", "[$model] limit=0, rotating")
                                } else {
                                    ApiKeyRotator.markRateLimited(key, model = model, cooldownMs = 60_000L, nowMs = nowMsFn())
                                    DiagnosticsLogger.warn("GeminiTTS", "[$model] Key rate-limited (429), rotating")
                                }
                            }
                            503 -> {
                                ApiKeyRotator.markOverloaded(key, model = model, cooldownMs = 15_000L, nowMs = nowMsFn())
                                DiagnosticsLogger.warn("GeminiTTS", "[$model] High demand (503), rotating")
                            }
                            401 -> {
                                ApiKeyRotator.markInvalid(key, nowMs = nowMsFn())
                                DiagnosticsLogger.warn("GeminiTTS", "[$model] Key invalid (401), rotating")
                            }
                            403 -> {
                                ApiKeyRotator.markForbidden(key, model = model, nowMs = nowMsFn())
                                DiagnosticsLogger.warn("GeminiTTS", "[$model] Key forbidden (403), rotating")
                            }
                            404 -> {
                                DiagnosticsLogger.warn("GeminiTTS", "[$model] Model not found (404); no model fallback (voice lock)")
                            }
                        }
                        throw HttpStatusException(code, body, "Gemini TTS [$model] HTTP $code: ${body.take(220)}")
                    }

                    val b64 = extractAudioBase64FromResponse(body)
                    val pcmBytes = HttpClientProvider.decodeBase64(b64)
                    check(pcmBytes.isNotEmpty()) { "Gemini TTS decoded empty audio buffer" }
                    // Gemini TTS returns 24kHz 16-bit mono PCM (L16)
                    HttpClientProvider.writeToFileAtomically(outputWav) { tmp ->
                        AudioPcmDsp.writePcmBytesAsWav(pcmBytes, tmp, sampleRate = 24_000, channels = 1)
                    }
                    return outputWav
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    val kind = NetworkRetryPolicy.classifyFailure(t)
                    val m = t.message.orEmpty()
                    if (kind == HttpFailureKind.NOT_FOUND_404 ||
                        kind == HttpFailureKind.BAD_REQUEST_400 ||
                        (kind == HttpFailureKind.RATE_LIMIT_429 && ApiKeyRotator.isQuotaZeroError(m) && quotaZeroHits >= minOf(keys.size, 3))
                    ) {
                        break
                    }
                    val isIo = kind == HttpFailureKind.TRANSIENT_IO || NetworkRetryPolicy.isConnectionResetOrIo(t)
                    if (isIo) {
                        HttpClientProvider.evictAllPools()
                        preferHttp11 = true
                    }
                    if (attempt + 1 < maxAttempts) {
                        val backoff = NetworkRetryPolicy.computeBackoffDelayMs(
                            attemptIndex = attempt.coerceAtMost(3),
                            baseDelayMs = if (isIo) 600L else 350L,
                            maxDelayMs = 5_000L
                        )
                        delayFn(backoff)
                    }
                }
            }
        }
        throw IllegalStateException("Gemini TTS failed across ${keys.size} key(s): ${lastErr?.message}", lastErr)
    }

    internal fun extractAudioBase64FromResponse(body: String): String {
        val cleaned = LlmTranslationEngine.extractJsonBlock(body)
        val root = LlmTranslationEngine.parseJsonLenient(cleaned)?.takeIf { it.isJsonObject }?.asJsonObject
            ?: LlmTranslationEngine.parseJsonLenient(body)?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalStateException("Gemini TTS returned invalid or non-object JSON")
        val candidates = root.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw IllegalStateException("Gemini TTS candidates missing")
        val firstCand = candidates.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalStateException("Gemini TTS candidates empty")
        val parts = firstCand.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw IllegalStateException("Gemini TTS content parts missing")
        val inline = parts.firstOrNull { el ->
            el.isJsonObject && (el.asJsonObject.get("inlineData")?.isJsonObject == true ||
                el.asJsonObject.get("inline_data")?.isJsonObject == true)
        }?.asJsonObject?.let { obj ->
            obj.get("inlineData")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: obj.get("inline_data")?.takeIf { it.isJsonObject }?.asJsonObject
        } ?: throw IllegalStateException("Gemini TTS returned no inlineData audio")
        return inline.get("data")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Gemini TTS inlineData missing data")
    }
}
