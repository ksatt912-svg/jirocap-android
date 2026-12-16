package com.jirocap.app.engine.tts

import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.local.SynthesisFlowMode
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.HttpStatusException
import com.jirocap.app.engine.audio.AudioPcmDsp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class TtsOrchestratorAndFlowTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun flowModeEnabledAcrossAllFourEnginesAndForcesClassicOnMultiVoiceDubbing() {
        assertEquals(
            SynthesisFlowMode.FLOW,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.EDGE_TTS, SynthesisFlowMode.FLOW)
        )
        assertEquals(
            SynthesisFlowMode.FLOW,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.NARA_OFFLINE, SynthesisFlowMode.FLOW)
        )
        assertEquals(
            SynthesisFlowMode.FLOW,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.GEMINI_TTS, SynthesisFlowMode.FLOW)
        )
        assertEquals(
            SynthesisFlowMode.FLOW,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.VOXCPM2, SynthesisFlowMode.FLOW)
        )
        assertEquals(
            SynthesisFlowMode.CLASSIC,
            TtsOrchestrator.resolveEffectiveFlowMode(
                TtsEngineType.EDGE_TTS,
                SynthesisFlowMode.FLOW,
                workflowMode = WorkflowMode.DUBBING,
                hasMultipleVoices = true
            )
        )
        assertEquals(
            SynthesisFlowMode.CLASSIC,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.VOXCPM2, SynthesisFlowMode.CLASSIC)
        )
    }

    @Test
    fun defaultVoiceCatalogUsesValidNaraVoiceCatalogKeysAndAllTwelveEdgeVoices() {
        val catalog = TtsOrchestrator.defaultVoiceCatalog()
        val naraCodes = catalog.filter { it.engineId == TtsEngineType.NARA_OFFLINE.id }.map { it.voiceCode }.toSet()
        assertEquals(setOf("shoon", "thazin", "ko-banyar", "htet-myat"), naraCodes)
        assertTrue(catalog.none { it.voiceCode == "nara_mini" })

        val edgeCodes = catalog.filter { it.engineId == TtsEngineType.EDGE_TTS.id }.map { it.voiceCode }.toSet()
        assertEquals(12, edgeCodes.size)
        assertEquals(
            setOf(
                "my-MM-NilarNeural",
                "my-MM-ThihaNeural",
                "en-US-AndrewMultilingualNeural",
                "en-US-AvaMultilingualNeural",
                "en-US-BrianMultilingualNeural",
                "en-US-EmmaMultilingualNeural",
                "en-AU-WilliamMultilingualNeural",
                "fr-FR-VivienneMultilingualNeural",
                "fr-FR-RemyMultilingualNeural",
                "it-IT-GiuseppeMultilingualNeural",
                "ko-KR-HyunsuMultilingualNeural",
                "pt-BR-ThalitaMultilingualNeural"
            ),
            edgeCodes
        )
    }

    @Test
    fun edgeTts403AndSocketResetTriggerGenderMatchedFallbackCascade() {
        assertTrue(TtsOrchestrator.isEdgeBlocked403(IllegalStateException("WebSocket HTTP 403 Forbidden")))
        assertTrue(TtsOrchestrator.isEdgeBlocked403(RuntimeException("EdgeTTS returned 403")))
        assertTrue(TtsOrchestrator.shouldFallbackFromEdge(SocketException("Connection reset")))
        assertTrue(TtsOrchestrator.shouldFallbackFromEdge(SocketTimeoutException("Read timed out")))
        assertTrue(TtsOrchestrator.shouldFallbackFromEdge(EOFException("Unexpected end of stream")))
        assertTrue(TtsOrchestrator.shouldFallbackFromEdge(IllegalStateException("EdgeTTS WebSocket closed (1006): abnormal")))

        assertEquals("Puck", TtsOrchestrator.fallbackGeminiVoiceFor("my-MM-ThihaNeural", "male"))
        assertEquals("Puck", TtsOrchestrator.fallbackGeminiVoiceFor("it-IT-GiuseppeMultilingualNeural"))
        assertEquals("Puck", TtsOrchestrator.fallbackGeminiVoiceFor("ko-KR-HyunsuMultilingualNeural"))
        assertEquals("Kore", TtsOrchestrator.fallbackGeminiVoiceFor("fr-FR-VivienneMultilingualNeural"))
        assertEquals("Kore", TtsOrchestrator.fallbackGeminiVoiceFor("my-MM-NilarNeural", "female"))

        val gemPlan = TtsOrchestrator.resolveEdgeFallbackPlan(
            hasGeminiKeys = true,
            installedNaraKeys = setOf("shoon"),
            voiceId = "my-MM-ThihaNeural",
            genderHint = "male"
        )
        assertEquals(EdgeFallbackEngine.GEMINI_TTS, gemPlan.engine)
        assertEquals("Puck", gemPlan.voiceId)

        val naraPlan = TtsOrchestrator.resolveEdgeFallbackPlan(
            hasGeminiKeys = false,
            installedNaraKeys = setOf("shoon", "ko-banyar"),
            voiceId = "my-MM-ThihaNeural",
            genderHint = "male"
        )
        assertEquals(EdgeFallbackEngine.NARA_OFFLINE, naraPlan.engine)
        assertEquals("ko-banyar", naraPlan.voiceId)
    }

    @Test
    fun cacheKeyInvalidatesWhenVoiceRatePitchOrEngineChanges() {
        val k1 = TtsOrchestrator.buildSegmentCacheKey(TtsEngineType.EDGE_TTS, "my-MM-NilarNeural", 0, 0, SynthesisFlowMode.CLASSIC, "မင်္ဂလာပါ")
        val k2 = TtsOrchestrator.buildSegmentCacheKey(TtsEngineType.EDGE_TTS, "my-MM-ThihaNeural", 0, 0, SynthesisFlowMode.CLASSIC, "မင်္ဂလာပါ")
        val k3 = TtsOrchestrator.buildSegmentCacheKey(TtsEngineType.EDGE_TTS, "my-MM-NilarNeural", 15, 0, SynthesisFlowMode.CLASSIC, "မင်္ဂလာပါ")
        val k4 = TtsOrchestrator.buildSegmentCacheKey(TtsEngineType.GEMINI_TTS, "my-MM-NilarNeural", 0, 0, SynthesisFlowMode.CLASSIC, "မင်္ဂလာပါ")
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
        assertNotEquals(k1, k4)
    }

    @Test
    fun edgeTtsFlowWordBoundaryJsonParsesOffsetsAndNeverThrowsOnLateBoundaries() {
        val sampleMetadata = """
            {"Metadata":[{"Type":"WordBoundary","Data":{"Offset":1000000,"Duration":4500000,"text":{"Text":"Hello"},}},{"Type":"WordBoundary","Data":{"Offset":6000000,"Duration":5000000,"text":{"Text":"world"}}}],}
        """.trimIndent()
        val boundaries = EdgeTtsClient.parseWordBoundaryJson(sampleMetadata)
        assertEquals(2, boundaries.size)
        assertEquals(100L, boundaries[0].offsetMs)
        assertEquals(450L, boundaries[0].durationMs)

        val spans = EdgeTtsClient.computeFlowLineTimeSpans(
            lines = listOf("Hello", "world"),
            boundaries = boundaries,
            totalDurationMs = 1300L
        )
        assertEquals(2, spans.size)
        assertTrue(spans[0].startMs < spans[0].endMs)
        assertTrue(spans[1].startMs >= spans[0].endMs)
        assertEquals(1300L, spans[1].endMs)

        // Regression test: late/overlapping boundaries on 6 lines must NEVER throw IllegalArgumentException
        val extremeBounds = (0 until 6).map { WordBoundaryMark(offsetMs = 5_000L, durationMs = 500L, text = "w$it") }
        val safeSpans = EdgeTtsClient.computeFlowLineTimeSpans(
            lines = List(6) { "Line $it" },
            boundaries = extremeBounds,
            totalDurationMs = 1_200L
        )
        assertEquals(6, safeSpans.size)
        for (i in safeSpans.indices) {
            assertTrue(safeSpans[i].endMs > safeSpans[i].startMs)
            if (i > 0) assertEquals(safeSpans[i - 1].endMs, safeSpans[i].startMs)
        }
        assertEquals(1_200L, safeSpans.last().endMs)
    }

    @Test
    fun recommendedWorkersEnableAdaptiveParallelSpeedupForEdgeGeminiAndVoxModal() {
        assertEquals(3, TtsOrchestrator.recommendedWorkerCount(TtsEngineType.EDGE_TTS, "", 0))
        assertEquals(4, TtsOrchestrator.recommendedWorkerCount(TtsEngineType.GEMINI_TTS, "", 35))
        assertEquals(2, TtsOrchestrator.recommendedWorkerCount(TtsEngineType.GEMINI_TTS, "", 2))
        assertEquals(4, TtsOrchestrator.recommendedWorkerCount(TtsEngineType.VOXCPM2, "https://abc--voxcpm2-fast.modal.run", 0))
        assertEquals(1, TtsOrchestrator.recommendedWorkerCount(TtsEngineType.VOXCPM2, "https://example.hf.space", 0))
        assertEquals(1, TtsOrchestrator.recommendedWorkerCount(TtsEngineType.NARA_OFFLINE, "", 10))
    }

    @Test
    fun edgeTtsClientRetriesSocketResetEvictsPoolsAndHandlesMultilingualFallback() = runBlocking {
        val attempts = AtomicInteger(0)
        val evictions = AtomicInteger(0)
        val delays = mutableListOf<Long>()

        val res = EdgeTtsClient.synthesizeBytesInternal(
            text = "မင်္ဂလာပါ",
            voiceName = "my-MM-NilarNeural",
            ratePercent = 0,
            pitchHz = 0,
            enableWordBoundary = false,
            attemptOnceFn = { _, _, _, _, _ ->
                if (attempts.getAndIncrement() < 2) {
                    throw SocketException("Connection reset")
                }
                EdgeSynthesisResult(byteArrayOf(1, 2, 3, 4), emptyList())
            },
            delayFn = { delays += it },
            pauseAwaitFn = {},
            evictPoolsFn = { evictions.incrementAndGet() }
        )
        assertEquals(3, attempts.get())
        assertEquals(2, evictions.get())
        assertEquals(2, delays.size)
        assertEquals(4, res.audioBytes.size)

        // Multilingual empty audio falls back to Burmese voice without throwing
        val voicesTried = mutableListOf<String>()
        val fbRes = EdgeTtsClient.synthesizeBytesInternal(
            text = "မင်္ဂလာပါ",
            voiceName = "en-US-AndrewMultilingualNeural",
            ratePercent = 0,
            pitchHz = 0,
            enableWordBoundary = false,
            attemptOnceFn = { _, v, _, _, _ ->
                voicesTried += v
                if (v.startsWith("en-US")) throw EdgeTtsClient.EmptyAudioException("empty")
                EdgeSynthesisResult(byteArrayOf(9, 8, 7), emptyList())
            },
            delayFn = {},
            pauseAwaitFn = {},
            evictPoolsFn = {}
        )
        assertEquals(listOf("en-US-AndrewMultilingualNeural", "my-MM-ThihaNeural"), voicesTried)
        assertEquals(3, fbRes.audioBytes.size)

        // Unrecoverable 403 after clock skew already tried should not loop endlessly
        var skewAttempts = 0
        var threw403 = false
        try {
            EdgeTtsClient.synthesizeBytesInternal(
                text = "hi",
                voiceName = "my-MM-NilarNeural",
                ratePercent = 0,
                pitchHz = 0,
                enableWordBoundary = false,
                attemptOnceFn = { _, _, _, _, _ ->
                    skewAttempts++
                    throw EdgeTtsClient.ClockSkewRetryException("403")
                },
                delayFn = {},
                pauseAwaitFn = {},
                evictPoolsFn = {}
            )
        } catch (_: HttpStatusException) {
            threw403 = true
        }
        assertTrue(threw403)
        assertEquals(2, skewAttempts)
    }

    @Test
    fun adaptiveConcurrencyGateStepsDownAndRecovers() = runBlocking {
        val now = AtomicLong(1_000L)
        val gate = AdaptiveConcurrencyGate(maxLimit = 3, minLimit = 1, cooldownMs = 5_000L) { now.get() }
        assertEquals(3, gate.currentLimit())

        assertEquals(2, gate.onTransientFailure())
        assertEquals(1, gate.onTransientFailure())
        assertEquals(1, gate.onTransientFailure()) // clamped at minLimit = 1

        // Successes during cooldown must not raise limit prematurely
        repeat(3) { gate.onSuccess() }
        assertEquals(1, gate.currentLimit())

        // After cooldown, 3 consecutive successes step up 1 -> 2
        now.addAndGet(6_000L)
        gate.onSuccess()
        gate.onSuccess()
        assertEquals(1, gate.currentLimit())
        assertEquals(2, gate.onSuccess())

        // Verify concurrency cap is respected under parallel load
        val active = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)
        (1..6).map {
            async {
                gate.withPermit {
                    val cur = active.incrementAndGet()
                    maxObserved.accumulateAndGet(cur, ::maxOf)
                    delay(15L)
                    active.decrementAndGet()
                }
            }
        }.awaitAll()
        assertTrue("Expected maxObserved <= 2, got ${maxObserved.get()}", maxObserved.get() <= 2)
    }

    @Test
    fun parallelClassicHandlesConnectionResetFallbackCacheKeysAndPartialResume() = runBlocking {
        val ttsDir = tempFolder.newFolder("tts_parallel")
        val samplePcm = ShortArray(24_000) { 200 } // 1000ms valid WAV

        fun makeSeg(idx: Int, text: String, audioPath: String? = null, status: SegmentStatus = SegmentStatus.TRANSLATED) =
            SegmentEntity(
                id = "seg_$idx",
                projectId = "p1",
                orderIndex = idx,
                startMs = idx * 1000L,
                endMs = (idx + 1) * 1000L,
                burmeseText = text,
                ttsAudioPath = audioPath,
                ttsDurationMs = if (audioPath != null) 1000L else 0L,
                status = status.name
            )

        val config = RenderConfigEntity(
            projectId = "p1",
            ttsEngineId = TtsEngineType.EDGE_TTS.id,
            ttsVoiceId = "my-MM-NilarNeural",
            synthesisFlowModeId = SynthesisFlowMode.CLASSIC.id
        )
        val settings = AppSettings(geminiKeysRaw = "gem-k1", allowTtsEngineFallback = true)

        // Pre-populate seg 0 (Edge cache) and seg 1 (Gemini fallback cache from earlier interrupted run)
        val edge0Key = TtsOrchestrator.buildSegmentCacheKey(
            TtsEngineType.EDGE_TTS, "my-MM-NilarNeural", 0, 0, SynthesisFlowMode.CLASSIC, "Line zero"
        )
        val edge0Wav = File(ttsDir, "seg_0_$edge0Key.wav")
        AudioPcmDsp.writeWavMono(samplePcm, 24_000, edge0Wav)

        val gem1Key = TtsOrchestrator.buildSegmentCacheKey(
            TtsEngineType.GEMINI_TTS, "Kore", 0, 0, SynthesisFlowMode.CLASSIC, "Line one"
        )
        val gem1Wav = File(ttsDir, "seg_1_$gem1Key.wav")
        AudioPcmDsp.writeWavMono(samplePcm, 24_000, gem1Wav)

        val segments = listOf(
            makeSeg(0, "Line zero", edge0Wav.absolutePath, SegmentStatus.TTS_READY),
            makeSeg(1, "Line one", gem1Wav.absolutePath, SegmentStatus.TTS_READY),
            makeSeg(2, "Line two"),
            makeSeg(3, "Line three")
        )

        val edgeCalls = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val geminiCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, String>>())
        val naraCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, String>>())
        val persisted = java.util.Collections.synchronizedList(mutableListOf<SegmentEntity>())

        val result = TtsOrchestrator.synthesizeParallelClassicInternal(
            ttsDir = ttsDir,
            initialEngine = TtsEngineType.EDGE_TTS,
            allSegments = segments,
            activeIndices = segments.indices.toList(),
            config = config,
            settings = settings,
            workers = 3,
            installedNaraVoicesProvider = { setOf("shoon") },
            edgeSynthFn = { seg, _, _, _ ->
                edgeCalls += seg.orderIndex
                throw SocketException("Connection reset")
            },
            geminiSynthFn = { seg, _, wav ->
                geminiCalls += seg.orderIndex to wav.name
                if (seg.orderIndex == 3) {
                    throw IllegalStateException("Gemini quota exhausted")
                }
                AudioPcmDsp.writeWavMono(samplePcm, 24_000, wav)
            },
            naraSynthFn = { seg, _, wav ->
                naraCalls += seg.orderIndex to wav.name
                AudioPcmDsp.writeWavMono(samplePcm, 24_000, wav)
            },
            onSegmentReady = { persisted += it },
            onProgress = { _, _ -> }
        )

        // Seg 0 and Seg 1 were BOTH resumed from cache without re-synthesis!
        assertFalse(0 in edgeCalls)
        assertFalse(1 in edgeCalls)
        assertFalse(geminiCalls.any { it.first == 0 || it.first == 1 })

        // Seg 2 fell back Edge -> Gemini and wrote under Gemini's cache key (NOT Edge's key!)
        val gem2Call = geminiCalls.firstOrNull { it.first == 2 }
        assertTrue(gem2Call != null)
        val expectedEdge2Key = TtsOrchestrator.buildSegmentCacheKey(
            TtsEngineType.EDGE_TTS, "my-MM-NilarNeural", 0, 0, SynthesisFlowMode.CLASSIC, "Line two"
        )
        assertFalse(gem2Call!!.second.contains(expectedEdge2Key))

        // Seg 3 cascaded Edge -> Gemini (failed) -> Nara Offline
        assertTrue(naraCalls.any { it.first == 3 })
        assertTrue(result.all { it.status == SegmentStatus.TTS_READY.name && it.ttsDurationMs > 0L })
        assertEquals(4, persisted.size)
    }

    @Test
    fun standaloneTtsModeThrowsWithoutMixingEnginesWhenFallbackDisabled() = runBlocking {
        val ttsDir = tempFolder.newFolder("tts_standalone")
        val samplePcm = ShortArray(2_400) { 1200 }
        val seg = SegmentEntity(
            projectId = "p_strict",
            orderIndex = 0,
            startMs = 0L,
            endMs = 1_500L,
            originalText = "Hello",
            burmeseText = "မင်္ဂလာပါ",
            status = SegmentStatus.TRANSLATED.name
        )
        val config = RenderConfigEntity(
            projectId = "p_strict",
            ttsEngineId = TtsEngineType.EDGE_TTS.id,
            ttsVoiceId = "my-MM-NilarNeural",
            synthesisFlowModeId = SynthesisFlowMode.CLASSIC.id
        )
        val settings = AppSettings(geminiKeysRaw = "gem-k1", allowTtsEngineFallback = false)

        val geminiCalls = AtomicInteger(0)
        val naraCalls = AtomicInteger(0)

        var thrown: Throwable? = null
        try {
            TtsOrchestrator.synthesizeParallelClassicInternal(
                ttsDir = ttsDir,
                initialEngine = TtsEngineType.EDGE_TTS,
                allSegments = listOf(seg),
                activeIndices = listOf(0),
                config = config,
                settings = settings,
                workers = 2,
                installedNaraVoicesProvider = { setOf("shoon") },
                edgeSynthFn = { _, _, _, _ -> throw SocketException("Connection reset") },
                geminiSynthFn = { _, _, wav ->
                    geminiCalls.incrementAndGet()
                    AudioPcmDsp.writeWavMono(samplePcm, 24_000, wav)
                },
                naraSynthFn = { _, _, wav ->
                    naraCalls.incrementAndGet()
                    AudioPcmDsp.writeWavMono(samplePcm, 24_000, wav)
                },
                onSegmentReady = {},
                onProgress = { _, _ -> }
            )
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue("Expected failure in strict standalone mode", thrown != null)
        assertEquals(0, geminiCalls.get())
        assertEquals(0, naraCalls.get())
    }

    @Test
    fun edgeTtsTransientFailureInvokesCallbackAndRecovers() = runBlocking {
        val transientCallbacks = AtomicInteger(0)
        var attempts = 0
        val res = EdgeTtsClient.synthesizeBytesInternal(
            text = "မင်္ဂလာပါ",
            voiceName = "my-MM-NilarNeural",
            ratePercent = 0,
            pitchHz = 0,
            enableWordBoundary = false,
            attemptOnceFn = { _, _, _, _, _ ->
                attempts++
                if (attempts < 3) throw SocketException("Connection reset")
                EdgeSynthesisResult(byteArrayOf(1, 2, 3, 4), emptyList())
            },
            delayFn = {},
            pauseAwaitFn = {},
            evictPoolsFn = {},
            onTransientFailure = { transientCallbacks.incrementAndGet() }
        )

        assertEquals(3, attempts)
        assertEquals(2, transientCallbacks.get())
        assertEquals(4, res.audioBytes.size)
    }
}
