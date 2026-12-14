package com.jirocap.app.engine.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.CopyOnWriteArrayList

data class GeminiModelPreset(
    val id: String,
    val label: String,
    val isTts: Boolean = false
)

data class FetchedGeminiModels(
    val textModels: List<String>,
    val ttsModels: List<String>,
    val totalCount: Int,
    val usedKeyIndex: Int
)

data class KeyTestSummary(
    val success: Boolean,
    val workingKeys: Int,
    val totalKeys: Int,
    val detail: String
)

/**
 * Curated active Gemini models (Free-key verified defaults first), exhaustive multi-model
 * auto-fallback pool (zero deprecated 404 models), live Google API discovery, and key tester.
 */
object GeminiModelCatalog {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /** Deprecated models that return HTTP 404 for new/free keys and must never clog fallback loops. */
    val deprecated404Models: Set<String> = setOf(
        "gemini-2.0-flash",
        "gemini-2.0-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-4-argon"
    )

    val curatedTextModels: List<GeminiModelPreset> = listOf(
        GeminiModelPreset("gemini-3.5-flash-lite", "3.5 Flash Lite (Free OK)"),
        GeminiModelPreset("gemini-flash-lite-latest", "Flash Lite Latest (Free OK)"),
        GeminiModelPreset("gemini-3.1-flash-lite", "3.1 Flash Lite (Free OK)"),
        GeminiModelPreset("gemini-3.1-flash-lite-preview", "3.1 Flash Lite Preview (Free OK)"),
        GeminiModelPreset("gemini-3-flash-preview", "3 Flash Preview (Free OK)"),
        GeminiModelPreset("gemini-3.5-flash", "3.5 Flash"),
        GeminiModelPreset("gemini-3.6-flash", "3.6 Flash"),
        GeminiModelPreset("gemini-3.7-flash", "3.7 Flash"),
        GeminiModelPreset("gemini-3.8-flash", "3.8 Flash"),
        GeminiModelPreset("gemini-flash-latest", "Flash Latest"),
        GeminiModelPreset("gemini-4-hydrogen", "4 Hydrogen"),
        GeminiModelPreset("gemma-4-31b-it", "Gemma 4 31B"),
        GeminiModelPreset("gemma-4-26b-a4b-it", "Gemma 4 26B")
    )

    val curatedTtsModels: List<GeminiModelPreset> = listOf(
        GeminiModelPreset("gemini-3.8-flash-tts", "3.8 Flash TTS (Free OK)", isTts = true),
        GeminiModelPreset("gemini-3.8-flash-lite-tts", "3.8 Flash Lite TTS (Free OK)", isTts = true),
        GeminiModelPreset("gemini-2.5-flash-preview-tts", "2.5 Flash TTS", isTts = true),
        GeminiModelPreset("gemini-2.5-pro-preview-tts", "2.5 Pro TTS", isTts = true)
    )

    /**
     * Full priority-ordered Auto-Fallback Pool of all working free-tier-eligible text/multimodal models.
     * Verified 200 OK models come first, followed by Flash & Hydrogen & Gemma models.
     */
    val defaultTextFallbackChain: List<String> = listOf(
        "gemini-3.5-flash-lite",
        "gemini-flash-lite-latest",
        "gemini-3.1-flash-lite",
        "gemini-3.1-flash-lite-preview",
        "gemini-3-flash-preview",
        "gemini-3.5-flash",
        "gemini-3.6-flash",
        "gemini-3.7-flash",
        "gemini-3.8-flash",
        "gemini-flash-latest",
        "gemini-4-hydrogen",
        "gemma-4-31b-it",
        "gemma-4-26b-a4b-it"
    )

    val defaultTtsFallbackChain: List<String> = listOf(
        "gemini-3.8-flash-tts",
        "gemini-3.8-flash-lite-tts",
        "gemini-2.5-flash-preview-tts"
    )

    private val discoveredTextPool = CopyOnWriteArrayList<String>()

    fun resolveActiveTextModelPool(
        primaryModel: String,
        fallbackModel: String,
        useFullPool: Boolean,
        hasMediaParts: Boolean
    ): List<String> {
        val base = buildList {
            add(primaryModel.trim())
            add(fallbackModel.trim())
            if (useFullPool) {
                addAll(defaultTextFallbackChain)
                addAll(discoveredTextPool)
            }
        }
            .filter { it.isNotBlank() && it.lowercase() !in deprecated404Models }
            .distinct()
            .ifEmpty { defaultTextFallbackChain }

        if (!hasMediaParts) return base
        // Keep multimodal-native Gemini models ahead of Gemma text models when sending audio/frames
        val (geminiFirst, gemmaLast) = base.partition { !it.startsWith("gemma-", ignoreCase = true) }
        return geminiFirst + gemmaLast
    }

    suspend fun fetchAvailableModels(keys: List<String>): FetchedGeminiModels = withContext(Dispatchers.IO) {
        val cleanKeys = keys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        require(cleanKeys.isNotEmpty()) { "Gemini API Key အနည်းဆုံး ၁ ခု ထည့်ပေးပါ။" }

        var lastError = "Failed to fetch models"
        for ((idx, key) in cleanKeys.withIndex()) {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100&key=$key")
                .get()
                .build()
            try {
                HttpClientProvider.standard.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code}: ${raw.take(140)}"
                        return@use
                    }
                    val root = JsonParser.parseString(raw).asJsonObject
                    val arr = root.getAsJsonArray("models") ?: JsonArray()
                    val textOut = LinkedHashSet<String>()
                    val ttsOut = LinkedHashSet<String>()
                    for (el in arr) {
                        if (!el.isJsonObject) continue
                        val obj = el.asJsonObject
                        val name = obj.get("name")?.asString?.removePrefix("models/")?.trim().orEmpty()
                        if (name.isBlank()) continue
                        val methods = obj.getAsJsonArray("supportedGenerationMethods")
                            ?.mapNotNull { m -> runCatching { m.asString }.getOrNull() }
                            .orEmpty()
                        if ("generateContent" !in methods) continue

                        val lower = name.lowercase()
                        if (lower in deprecated404Models) continue
                        when {
                            lower.contains("-tts") -> ttsOut.add(name)
                            lower.contains("image") ||
                                lower.contains("nano-banana") ||
                                lower.contains("lyria") ||
                                lower.contains("computer-use") ||
                                lower.contains("robotics") ||
                                lower.contains("deep-research") ||
                                lower.contains("antigravity") ||
                                lower.contains("transcribe") -> {
                                // Skip specialized non-general models
                            }
                            lower.startsWith("gemini-") || lower.startsWith("gemma-") -> textOut.add(name)
                        }
                    }
                    val safeExtraPool = textOut.filter { m ->
                        val l = m.lowercase()
                        !l.contains("-pro") && !l.contains("carbon") && !l.contains("neon")
                    }
                    discoveredTextPool.clear()
                    discoveredTextPool.addAll(safeExtraPool)

                    return@withContext FetchedGeminiModels(
                        textModels = textOut.toList(),
                        ttsModels = ttsOut.toList(),
                        totalCount = arr.size(),
                        usedKeyIndex = idx + 1
                    )
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
        error("Fetch models failed: $lastError")
    }

    suspend fun testApiKeys(keys: List<String>, textModel: String): KeyTestSummary = withContext(Dispatchers.IO) {
        val cleanKeys = keys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanKeys.isEmpty()) {
            return@withContext KeyTestSummary(false, 0, 0, "API Key မထည့်ရသေးပါ။")
        }
        val targetModel = textModel.trim()
            .takeIf { it.isNotBlank() && it.lowercase() !in deprecated404Models }
            ?: "gemini-3.5-flash-lite"
        val payloadJson = gson.toJson(
            JsonObject().apply {
                add("contents", JsonArray().apply {
                    add(JsonObject().apply {
                        add("parts", JsonArray().apply {
                            add(JsonObject().apply { addProperty("text", "Reply OK") })
                        })
                    })
                })
            }
        )

        var okCount = 0
        var rateLimitedCount = 0
        var lastDetail = ""
        val maxToTest = cleanKeys.size.coerceAtMost(5)
        for (i in 0 until maxToTest) {
            val key = cleanKeys[i]
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$targetModel:generateContent?key=$key")
                .post(payloadJson.toRequestBody(jsonMedia))
                .build()
            try {
                HttpClientProvider.standard.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    when {
                        resp.isSuccessful -> {
                            okCount++
                            lastDetail = "$targetModel OK"
                        }
                        resp.code == 429 && !ApiKeyRotator.isQuotaZeroError(raw) -> {
                            rateLimitedCount++
                            lastDetail = "HTTP 429 (Temporary rate limit)"
                        }
                        resp.code == 503 -> {
                            okCount++
                            lastDetail = "Key valid ($targetModel 503 high demand)"
                        }
                        else -> {
                            val errMsg = runCatching {
                                JsonParser.parseString(raw).asJsonObject
                                    .getAsJsonObject("error")?.get("message")?.asString
                            }.getOrNull() ?: raw.take(120)
                            lastDetail = "HTTP ${resp.code}: ${errMsg.take(110)}"
                        }
                    }
                }
            } catch (t: Throwable) {
                lastDetail = t.message ?: t.javaClass.simpleName
            }
        }
        val testedLabel = if (cleanKeys.size > maxToTest) " (tested $maxToTest/${cleanKeys.size})" else ""
        val success = okCount > 0 || rateLimitedCount > 0
        val detail = when {
            okCount > 0 -> "OK: $okCount/$maxToTest keys active$testedLabel · $lastDetail"
            rateLimitedCount > 0 -> "WARN: $rateLimitedCount/$maxToTest keys valid but rate-limited$testedLabel"
            else -> "Failed ($lastDetail)"
        }
        KeyTestSummary(success = success, workingKeys = okCount, totalKeys = cleanKeys.size, detail = detail)
    }
}
