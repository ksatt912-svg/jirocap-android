package com.jirocap.app.engine.tts

import com.jirocap.app.data.local.SynthesisFlowMode
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.WorkflowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsOrchestratorAndFlowTest {

    @Test
    fun flowModeOnlyAllowedOnEdgeTtsAndForcesClassicOtherwiseAndOnMultiVoiceDubbing() {
        assertEquals(
            SynthesisFlowMode.FLOW,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.EDGE_TTS, SynthesisFlowMode.FLOW)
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
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.NARA_OFFLINE, SynthesisFlowMode.FLOW)
        )
        assertEquals(
            SynthesisFlowMode.CLASSIC,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.GEMINI_TTS, SynthesisFlowMode.FLOW)
        )
        assertEquals(
            SynthesisFlowMode.CLASSIC,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.VOXCPM2, SynthesisFlowMode.FLOW)
        )
    }

    @Test
    fun defaultVoiceCatalogUsesValidNaraVoiceCatalogKeysWithoutLegacyNaraMini() {
        val catalog = TtsOrchestrator.defaultVoiceCatalog()
        val naraCodes = catalog.filter { it.engineId == TtsEngineType.NARA_OFFLINE.id }.map { it.voiceCode }.toSet()
        assertEquals(setOf("shoon", "thazin", "ko-banyar", "htet-myat"), naraCodes)
        assertTrue(catalog.none { it.voiceCode == "nara_mini" })
    }

    @Test
    fun edgeTts403TriggersGenderMatchedGeminiFallback() {
        assertTrue(TtsOrchestrator.isEdgeBlocked403(IllegalStateException("WebSocket HTTP 403 Forbidden")))
        assertTrue(TtsOrchestrator.isEdgeBlocked403(RuntimeException("EdgeTTS returned 403")))
        assertEquals("Puck", TtsOrchestrator.fallbackGeminiVoiceFor("my-MM-ThihaNeural", "male"))
        assertEquals("Kore", TtsOrchestrator.fallbackGeminiVoiceFor("my-MM-NilarNeural", "female"))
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
            {"Metadata":[{"Type":"WordBoundary","Data":{"Offset":1000000,"Duration":4500000,"text":{"Text":"Hello"}}},{"Type":"WordBoundary","Data":{"Offset":6000000,"Duration":5000000,"text":{"Text":"world"}}}]}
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
}
