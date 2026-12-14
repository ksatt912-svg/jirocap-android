package com.jirocap.app.engine.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jirocap.app.data.local.LlmProviderType
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class InlineMediaPart(
    val mimeType: String,
    val base64Data: String
)

object LlmTranslationEngine {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun generateText(
        prompt: String,
        settings: AppSettings,
        mediaParts: List<InlineMediaPart> = emptyList(),
        requireGemini: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val provider = if (requireGemini || mediaParts.isNotEmpty()) {
            LlmProviderType.GEMINI
        } else {
            LlmProviderType.fromId(settings.preferredLlmProvider)
        }
        when (provider) {
            LlmProviderType.GEMINI -> callGeminiWithRotation(prompt, settings, mediaParts)
            LlmProviderType.DEEPSEEK -> callOpenAiCompatible(
                endpoint = "https://api.deepseek.com/chat/completions",
                apiKey = settings.deepSeekApiKey,
                model = "deepseek-chat",
                prompt = prompt
            )
            LlmProviderType.OPENROUTER -> callOpenAiCompatible(
                endpoint = "https://openrouter.ai/api/v1/chat/completions",
                apiKey = settings.openRouterApiKey,
                model = settings.openRouterModel.ifBlank { "google/gemini-2.5-flash" },
                prompt = prompt
            )
            LlmProviderType.GROQ -> callOpenAiCompatible(
                endpoint = "https://api.groq.com/openai/v1/chat/completions",
                apiKey = settings.groqApiKey,
                model = "llama-3.3-70b-versatile",
                prompt = prompt
            )
        }
    }

    /**
     * Rotates cleanly across ALL configured Gemini keys (unlimited) AND the full active model pool
     * (13+ verified free-tier-eligible models), skipping dead 404 / limit:0 models cleanly and retrying
     * after a brief breather if transient 429/503 spikes hit the whole pool on round 1.
     */
    private suspend fun callGeminiWithRotation(
        prompt: String,
        settings: AppSettings,
        mediaParts: List<InlineMediaPart>
    ): String {
        val keys = settings.geminiKeyList()
        require(keys.isNotEmpty()) { "Gemini API Key မရှိပါ။ Settings ထဲမှာ Key ထည့်ပါ။" }
        val models = GeminiModelCatalog.resolveActiveTextModelPool(
            primaryModel = settings.geminiTextModel,
            fallbackModel = settings.geminiFallbackModel,
            useFullPool = settings.useAllGeminiModelsPool,
            hasMediaParts = mediaParts.isNotEmpty()
        )

        var lastError: Throwable? = null
        val deadThisCall = LinkedHashSet<String>()
        val maxRounds = 2
        for (round in 1..maxRounds) {
            var sawTransientError = false
            for (model in models) {
                if (model in deadThisCall) continue
                val triedForModel = LinkedHashSet<String>()
                var quotaZeroHits = 0
                var overloadHits = 0
                val attemptsForModel = keys.size.coerceAtLeast(1)
                for (attempt in 0 until attemptsForModel) {
                    val key = ApiKeyRotator.pickNextKey(keys, model = model, excludeKeys = triedForModel)
                        ?: keys[attempt % keys.size]
                    triedForModel.add(key)
                    try {
                        return callGeminiSingle(key, model, prompt, mediaParts)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        val msg = t.message.orEmpty()
                        when {
                            msg.contains("404") || msg.contains("no longer available", ignoreCase = true) || msg.contains("not found", ignoreCase = true) -> {
                                deadThisCall.add(model)
                                DiagnosticsLogger.warn("Gemini", "Model $model deprecated/404 -> skipping permanently")
                                if (lastError == null) lastError = t
                                break
                            }
                            msg.contains("429") || msg.contains("RESOURCE_EXHAUSTED") -> {
                                lastError = t
                                if (ApiKeyRotator.isQuotaZeroError(msg)) {
                                    ApiKeyRotator.markRateLimited(key, model = model, cooldownMs = 1_800_000L)
                                    quotaZeroHits++
                                    DiagnosticsLogger.warn("Gemini", "[$model] Free tier limit=0, rotating")
                                    if (quotaZeroHits >= minOf(keys.size, 2)) {
                                        deadThisCall.add(model)
                                        break
                                    }
                                } else {
                                    sawTransientError = true
                                    ApiKeyRotator.markRateLimited(key, model = model, cooldownMs = 60_000L)
                                    DiagnosticsLogger.log("Gemini", "[$model] Key rate limited (429), rotating key")
                                    delay(220L)
                                }
                            }
                            msg.contains("503") || msg.contains("UNAVAILABLE") -> {
                                lastError = t
                                sawTransientError = true
                                overloadHits++
                                ApiKeyRotator.markOverloaded(key, model = model, cooldownMs = 15_000L)
                                DiagnosticsLogger.warn("Gemini", "[$model] High demand (503), rotating key/model")
                                if (overloadHits >= minOf(keys.size, 3)) break
                                delay(250L)
                            }
                            msg.contains("401") || msg.contains("403") || msg.contains("API_KEY_INVALID") -> {
                                lastError = t
                                ApiKeyRotator.markInvalid(key)
                                DiagnosticsLogger.log("Gemini", "[$model] Key rejected, skipping")
                            }
                            else -> {
                                lastError = t
                                sawTransientError = true
                                delay(350L)
                            }
                        }
                    }
                }
            }
            if (!sawTransientError || round >= maxRounds) break
            DiagnosticsLogger.warn("Gemini", "All models temporarily busy (429/503), waiting 2.5s before round ${round + 1}...")
            delay(2_500L)
        }
        throw IllegalStateException("Gemini API ခေါ်မရပါ: ${lastError?.message ?: "unknown error"}", lastError)
    }

    private fun callGeminiSingle(
        apiKey: String,
        model: String,
        prompt: String,
        mediaParts: List<InlineMediaPart>
    ): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val parts = JsonArray()
        mediaParts.forEach { media ->
            val inlineObj = JsonObject().apply {
                addProperty("mime_type", media.mimeType)
                addProperty("data", media.base64Data)
            }
            parts.add(JsonObject().apply { add("inline_data", inlineObj) })
        }
        parts.add(JsonObject().apply { addProperty("text", prompt) })

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("parts", parts)
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.35)
                addProperty("responseMimeType", "application/json")
            })
        }

        val req = Request.Builder()
            .url(url)
            .post(gson.toJson(payload).toRequestBody(jsonMedia))
            .build()
        HttpClientProvider.defaultClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${body.take(260)}")
            }
            val root = JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalStateException("Gemini returned non-object JSON")
            val candidates = root.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: throw IllegalStateException("Gemini candidates empty")
            val firstCand = candidates.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalStateException("Gemini candidates empty")
            val firstParts = firstCand.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: throw IllegalStateException("Gemini content parts missing")
            return buildString {
                firstParts.forEach { el ->
                    el.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let { append(it) }
                }
            }.trim()
        }
    }

    private fun callOpenAiCompatible(
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String
    ): String {
        require(apiKey.isNotBlank()) { "API key missing for $endpoint" }
        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", 0.35)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", prompt)
                })
            })
        }
        val req = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(gson.toJson(payload).toRequestBody(jsonMedia))
            .build()
        HttpClientProvider.defaultClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${body.take(260)}")
            }
            val root = JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalStateException("LLM returned non-object JSON")
            val choices = root.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: throw IllegalStateException("LLM choices missing")
            val first = choices.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalStateException("LLM choices empty")
            return first.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("content")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        }
    }

    fun parseIdTextItemsJson(rawJson: String): Map<Int, String> {
        val cleaned = extractJsonBlock(rawJson)
        val rootEl = runCatching { JsonParser.parseString(cleaned) }.getOrNull() ?: return emptyMap()
        if (!rootEl.isJsonObject) return emptyMap()
        val arr = rootEl.asJsonObject.get("items")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyMap()
        val out = LinkedHashMap<Int, String>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.toIntOrNull() ?: continue
            val text = o.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            out[id] = text
        }
        return out
    }

    fun extractJsonBlock(raw: String): String {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) return trimmed.substring(start, end + 1)
        val arrStart = trimmed.indexOf('[')
        val arrEnd = trimmed.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) return trimmed.substring(arrStart, arrEnd + 1)
        return trimmed
    }
}
