package com.jirocap.app.engine.tts

import com.jirocap.app.data.local.SynthesisFlowMode
import com.jirocap.app.data.local.TtsEngineType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsOrchestratorAndFlowTest {

    @Test
    fun flowModeOnlyAllowedOnEdgeTtsAndForcesClassicOtherwise() {
        assertEquals(
            SynthesisFlowMode.FLOW,
            TtsOrchestrator.resolveEffectiveFlowMode(TtsEngineType.EDGE_TTS, SynthesisFlowMode.FLOW)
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
    fun edgeTts403TriggersGeminiFallbackDetection() {
        assertTrue(TtsOrchestrator.isEdgeBlocked403(IllegalStateException("WebSocket HTTP 403 Forbidden")))
        assertTrue(TtsOrchestrator.isEdgeBlocked403(RuntimeException("EdgeTTS returned 403")))
    }

    @Test
    fun edgeTtsFlowWordBoundaryJsonParsesOffsetsAndMapsLines() {
        val sampleMetadata = """
            {"Metadata":[{"Type":"WordBoundary","Data":{"Offset":1000000,"Duration":4500000,"text":{"Text":"Hello"}}},{"Type":"WordBoundary","Data":{"Offset":6000000,"Duration":5000000,"text":{"Text":"world"}}}]}
        """.trimIndent()
        val boundaries = EdgeTtsClient.parseWordBoundaryJson(sampleMetadata)
        assertEquals(2, boundaries.size)
        assertEquals(100L, boundaries[0].offsetMs)
        assertEquals(450L, boundaries[0].durationMs)
        assertEquals("Hello", boundaries[0].text)
        assertEquals(600L, boundaries[1].offsetMs)

        val spans = EdgeTtsClient.computeFlowLineTimeSpans(
            lines = listOf("Hello", "world"),
            boundaries = boundaries,
            totalDurationMs = 1300L
        )
        assertEquals(2, spans.size)
        assertTrue(spans[0].startMs < spans[0].endMs)
        assertTrue(spans[1].startMs >= spans[0].endMs)
        assertEquals(1300L, spans[1].endMs)
    }
}
