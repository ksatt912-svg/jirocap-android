package com.jirocap.app.engine.ai

import com.jirocap.app.data.local.LlmProviderType
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioPcmDsp
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger

class LlmAndTranscriptionRetryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun reset() {
        ApiKeyRotator.clearCooldowns()
    }

    private fun readRequestBody(req: Request): String {
        val buf = okio.Buffer()
        req.body?.writeTo(buf)
        return buf.readUtf8()
    }

    @Test
    fun openAiCompatibleRetriesSocketResetAnd429AndDegradesToHttp11() = runBlocking {
        val attempts = AtomicInteger(0)
        val http11Flags = mutableListOf<Boolean>()

        val result = LlmTranslationEngine.callOpenAiCompatible(
            endpoint = "https://api.deepseek.com/chat/completions",
            apiKey = "ds-key",
            model = "deepseek-chat",
            prompt = "Translate hello",
            httpExecutor = { _, preferHttp11 ->
                http11Flags += preferHttp11
                when (attempts.getAndIncrement()) {
                    0 -> throw SocketException("Connection reset")
                    1 -> 429 to """{"error":"rate_limit"}"""
                    else -> 200 to """{"choices":[{"message":{"content":"မင်္ဂလာပါ"}}]}"""
                }
            },
            delayFn = {}
        )

        assertEquals("မင်္ဂလာပါ", result)
        assertEquals(3, attempts.get())
        assertEquals(listOf(false, true, true), http11Flags)
    }

    @Test
    fun openAiCompatibleMediaPartsAutoRouteToGeminiAndFallbackFromFailedOpenAi() = runBlocking {
        val seenUrls = mutableListOf<String>()
        val settings = AppSettings(
            preferredLlmProvider = LlmProviderType.DEEPSEEK.id,
            deepSeekApiKey = "ds-key",
            geminiKeysRaw = "gem-key-1",
            geminiTextModel = "gemini-3.5-flash-lite",
            useAllGeminiModelsPool = false
        )

        // Direct callOpenAiCompatible with inline media must route to Gemini
        val directMediaRes = LlmTranslationEngine.callOpenAiCompatible(
            endpoint = "https://api.deepseek.com/chat/completions",
            apiKey = "ds-key",
            model = "deepseek-chat",
            prompt = "Describe audio",
            mediaParts = listOf(InlineMediaPart("audio/wav", "AAAA")),
            settings = settings,
            httpExecutor = { req, _ ->
                seenUrls += req.url.toString()
                200 to """{"candidates":[{"content":{"parts":[{"text":"ok-media"}]}}]}"""
            },
            delayFn = {}
        )
        assertEquals("ok-media", directMediaRes)
        assertTrue(seenUrls.single().contains("generativelanguage.googleapis.com"))

        // DeepSeek fatal 401 falls back cleanly to Gemini when Gemini keys are present
        val fallbackUrls = mutableListOf<String>()
        val fallbackRes = LlmTranslationEngine.generateTextInternal(
            prompt = "Translate",
            settings = settings,
            httpExecutor = { req, _ ->
                val url = req.url.toString()
                fallbackUrls += url
                if (url.contains("deepseek.com")) {
                    401 to "Unauthorized"
                } else {
                    200 to """{"candidates":[{"content":{"parts":[{"text":"gemini-fallback-ok"}]}}]}"""
                }
            },
            delayFn = {}
        )
        assertEquals("gemini-fallback-ok", fallbackRes)
        assertTrue(fallbackUrls.any { it.contains("deepseek.com") })
        assertTrue(fallbackUrls.any { it.contains("generativelanguage.googleapis.com") })
    }

    @Test
    fun geminiOmitsJsonMimeForGemmaAndRecoversFromHttp400JsonRejection() = runBlocking {
        val bodies = mutableListOf<String>()
        val settingsGemma = AppSettings(
            geminiKeysRaw = "gem-key-1",
            geminiTextModel = "gemma-4-31b-it",
            geminiFallbackModel = "gemma-4-26b-a4b-it",
            useAllGeminiModelsPool = false
        )
        val gemmaResult = LlmTranslationEngine.callGeminiWithRotation(
            prompt = "Return json",
            settings = settingsGemma,
            mediaParts = emptyList(),
            httpExecutor = { req, _ ->
                bodies += readRequestBody(req)
                200 to """{"candidates":[{"content":{"parts":[{"text":"{}"}]}}]}"""
            },
            delayFn = {}
        )
        assertEquals("{}", gemmaResult)
        assertFalse(bodies.single().contains("responseMimeType"))

        // Non-gemma model that rejects responseMimeType with HTTP 400 should retry immediately without it
        val retryBodies = mutableListOf<String>()
        val settingsGemini = AppSettings(
            geminiKeysRaw = "gem-key-1",
            geminiTextModel = "gemini-3.5-flash-lite",
            geminiFallbackModel = "gemini-flash-lite-latest",
            useAllGeminiModelsPool = false
        )
        val recovered = LlmTranslationEngine.callGeminiWithRotation(
            prompt = "Return json",
            settings = settingsGemini,
            mediaParts = emptyList(),
            httpExecutor = { req, _ ->
                val body = readRequestBody(req)
                retryBodies += body
                if (body.contains("responseMimeType")) {
                    400 to """{"error":{"message":"JSON mode is not enabled for this model"}}"""
                } else {
                    200 to """{"candidates":[{"content":{"parts":[{"text":"{\"ok\":true}"}]}}]}"""
                }
            },
            delayFn = {}
        )
        assertEquals("{\"ok\":true}", recovered)
        assertEquals(2, retryBodies.size)
        assertTrue(retryBodies[0].contains("responseMimeType"))
        assertFalse(retryBodies[1].contains("responseMimeType"))
    }

    @Test
    fun geminiHonorsEarliestCooldownWaitAndDoesNotGloballyBanOn403() = runBlocking {
        val now = 2_000_000L
        ApiKeyRotator.markRateLimited("K1", model = "gemini-3.5-flash-lite", cooldownMs = 1_200L, nowMs = now)
        val delays = mutableListOf<Long>()
        val settings = AppSettings(
            geminiKeysRaw = "K1",
            geminiTextModel = "gemini-3.5-flash-lite",
            geminiFallbackModel = "gemini-3.5-flash-lite",
            useAllGeminiModelsPool = false
        )
        val out = LlmTranslationEngine.callGeminiWithRotation(
            prompt = "hi",
            settings = settings,
            mediaParts = emptyList(),
            httpExecutor = { _, _ -> 200 to """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}""" },
            delayFn = { delays += it },
            nowMsFn = { now }
        )
        assertEquals("ok", out)
        assertEquals(listOf(1_200L), delays)

        // 403 on model A should not 1-hour ban K1 on model B
        ApiKeyRotator.clearCooldowns()
        val settingsTwoModels = AppSettings(
            geminiKeysRaw = "K1",
            geminiTextModel = "gemini-3.5-flash-lite",
            geminiFallbackModel = "gemini-3.8-flash",
            useAllGeminiModelsPool = false
        )
        val res2 = LlmTranslationEngine.callGeminiWithRotation(
            prompt = "hi",
            settings = settingsTwoModels,
            mediaParts = emptyList(),
            httpExecutor = { req, _ ->
                if (req.url.toString().contains("gemini-3.5-flash-lite")) {
                    403 to "Forbidden in region"
                } else {
                    200 to """{"candidates":[{"content":{"parts":[{"text":"ok-38"}]}}]}"""
                }
            },
            delayFn = {},
            nowMsFn = { now }
        )
        assertEquals("ok-38", res2)
        // K1 is still immediately available on an untouched model
        assertEquals(0L, ApiKeyRotator.earliestWaitMs(listOf("K1"), model = "gemini-4-hydrogen", nowMs = now + 100L))
    }

    @Test
    fun transcriptionRetriesGroqAndFallsBackToGeminiWithJsonRetry() = runBlocking {
        val wav = File(tempFolder.newFolder("transcribe"), "sample.wav")
        AudioPcmDsp.writeWavMono(ShortArray(16_000) { 100 }, 16_000, wav)
        val settings = AppSettings(groqApiKey = "groq-key", geminiKeysRaw = "gem-key")

        // 1. Groq transient reset then success
        val groqAttempts = AtomicInteger(0)
        val groqSegs = TranscriptionEngine.transcribeAudioFileInternal(
            audioFile = wav,
            projectId = "p1",
            settings = settings,
            groqExecutor = { _, _ ->
                if (groqAttempts.getAndIncrement() == 0) {
                    throw SocketException("Connection reset")
                }
                200 to """{"segments":[{"start":0.0,"end":1.5,"text":"Hello world"}]}"""
            },
            geminiTextFn = { _, _, _ -> error("should not hit Gemini") },
            delayFn = {}
        )
        assertEquals(2, groqAttempts.get())
        assertEquals(1, groqSegs.size)
        assertEquals("Hello world", groqSegs[0].originalText)

        // 2. Groq non-retryable 401 -> falls back cleanly to Gemini -> Gemini retries malformed JSON once
        val geminiAttempts = AtomicInteger(0)
        val fallbackSegs = TranscriptionEngine.transcribeAudioFileInternal(
            audioFile = wav,
            projectId = "p1",
            settings = settings,
            groqExecutor = { _, _ -> 401 to "Invalid Groq key" },
            geminiTextFn = { _, _, _ ->
                if (geminiAttempts.getAndIncrement() == 0) {
                    "not valid json at all"
                } else {
                    """{"segments":[{"start":0.2,"end":2.0,"text":"Gemini transcript"}]}"""
                }
            },
            delayFn = {}
        )
        assertEquals(2, geminiAttempts.get())
        assertEquals(1, fallbackSegs.size)
        assertEquals("Gemini transcript", fallbackSegs[0].originalText)
    }
}
