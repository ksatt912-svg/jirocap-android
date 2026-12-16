package com.jirocap.app.engine.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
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
import java.io.StringReader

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
            val root = parseJsonLenient(body)?.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalStateException("Gemini returned invalid or non-object JSON: ${body.take(180)}")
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
            val root = parseJsonLenient(body)?.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalStateException("LLM returned invalid or non-object JSON: ${body.take(180)}")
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
        val rootEl = parseJsonLenient(cleaned)
        val out = LinkedHashMap<Int, String>()

        fun collectFromArray(arr: JsonArray) {
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val id = o.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.toIntOrNull() ?: continue
                val text = o.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                out[id] = text
            }
        }

        when {
            rootEl != null && rootEl.isJsonObject -> {
                val arr = rootEl.asJsonObject.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                if (arr != null) collectFromArray(arr)
            }
            rootEl != null && rootEl.isJsonArray -> collectFromArray(rootEl.asJsonArray)
        }
        if (out.isEmpty() && cleaned.startsWith("{")) {
            val wrapped = parseJsonLenient("[$cleaned]")
            if (wrapped != null && wrapped.isJsonArray) {
                collectFromArray(wrapped.asJsonArray)
            }
        }
        if (out.isEmpty()) {
            for (objStr in extractObjectCandidates(cleaned)) {
                val obj = parseJsonLenient(objStr)?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.toIntOrNull() ?: continue
                val text = obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                out[id] = text
            }
        }
        return out
    }

    fun parseJsonLenient(raw: String): JsonElement? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        fun tryParse(text: String): JsonElement? = runCatching {
            val reader = JsonReader(StringReader(text)).apply {
                strictness = Strictness.LENIENT
            }
            JsonParser.parseReader(reader)
        }.getOrNull()

        return tryParse(trimmed) ?: tryParse(sanitizeJsonForGson(trimmed))
    }

    internal fun sanitizeJsonForGson(raw: String): String {
        val sb = StringBuilder(raw.length)
        var inString = false
        var escaped = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (escaped) {
                sb.append(c)
                escaped = false
                i++
                continue
            }
            if (inString) {
                when (c) {
                    '\\' -> {
                        sb.append(c)
                        escaped = true
                    }
                    '"' -> {
                        sb.append(c)
                        inString = false
                    }
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c.code < 0x20) sb.append(' ') else sb.append(c)
                }
                i++
                continue
            }
            if (c == '"') {
                inString = true
                sb.append(c)
                i++
                continue
            }
            if (c == ',') {
                var j = i + 1
                while (j < raw.length && raw[j].isWhitespace()) j++
                if (j < raw.length && (raw[j] == ']' || raw[j] == '}')) {
                    i++
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /**
     * Scans potentially truncated/malformed JSON text for balanced `{...}` leaf/item objects.
     * Useful when an LLM response is cut off mid-array or has a syntax error in one later item.
     */
    internal fun extractObjectCandidates(text: String): List<String> {
        val results = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            if (text[i] != '{') {
                i++
                continue
            }
            var depth = 0
            var inString = false
            var escaped = false
            var j = i
            var closed = false
            while (j < text.length) {
                val c = text[j]
                if (escaped) {
                    escaped = false
                    j++
                    continue
                }
                if (inString) {
                    when (c) {
                        '\\' -> escaped = true
                        '"' -> inString = false
                    }
                    j++
                    continue
                }
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val slice = text.substring(i, j + 1)
                            // Skip outer wrapper objects like {"segments":[...]} or {"items":[...]} and descend into their items
                            val isWrapper = Regex("""^\{\s*["']?(?:segments|items)["']?\s*:""").containsMatchIn(slice)
                            if (!isWrapper) {
                                results += slice
                                i = j + 1
                            } else {
                                i++
                            }
                            closed = true
                            break
                        }
                    }
                }
                j++
            }
            if (!closed) {
                i++
            }
        }
        return results
    }

    fun extractJsonBlock(raw: String): String {
        val fenced = Regex("""```(?:json)?\s*([\s\S]*?)\s*```""", RegexOption.IGNORE_CASE)
            .find(raw)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
        val candidate = (fenced ?: raw).trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val objStart = candidate.indexOf('{')
        val arrStart = candidate.indexOf('[')
        val start = when {
            objStart >= 0 && arrStart >= 0 -> minOf(objStart, arrStart)
            objStart >= 0 -> objStart
            arrStart >= 0 -> arrStart
            else -> return candidate
        }

        val openChar = candidate[start]
        val closeChar = if (openChar == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until candidate.length) {
            val c = candidate[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inString) {
                when (c) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) {
                        val firstBlock = candidate.substring(start, i + 1)
                        if (openChar == '{') {
                            val tail = candidate.substring(i + 1).trimStart()
                            if (tail.startsWith(",")) {
                                val lastBrace = candidate.lastIndexOf('}')
                                if (lastBrace > i) {
                                    return "[" + candidate.substring(start, lastBrace + 1) + "]"
                                }
                            }
                        }
                        return firstBlock
                    }
                }
            }
        }
        return candidate.substring(start)
    }
}
