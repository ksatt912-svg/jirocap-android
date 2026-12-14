package com.jirocap.app.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class AudioDspAndSmartSplitTest {

    @Test
    fun trimEdgeLongSilencesCompressesOneSecondPauseToQuarterSecond() {
        val sr = 16_000
        val speechA = ShortArray(sr / 2) { i -> (sin(i * 0.08) * 14000).toInt().toShort() }
        val longPause = ShortArray(sr) { 0 } // 1.0s silence
        val speechB = ShortArray(sr / 2) { i -> (sin(i * 0.08) * 14000).toInt().toShort() }
        val combined = speechA + longPause + speechB

        val trimmed = AudioPcmDsp.trimLongSilences(
            samples = combined,
            sampleRate = sr,
            minSilenceMs = 900,
            keepSilenceMs = 250
        )
        // Original = 2.0s (32000 samples); trimmed should be ~1.25s (20000 samples)
        assertTrue("Expected trimmed < 23000 samples, got ${trimmed.size}", trimmed.size in 18_500..23_000)
    }

    @Test
    fun loudnessNormalizationTargetsMinus18LufsWithoutClipping() {
        val sr = 16_000
        val quiet = ShortArray(sr) { i -> (sin(i * 0.05) * 900).toInt().toShort() }
        val normalized = AudioPcmDsp.normalizeToMinus18Lufs(quiet)
        val peak = normalized.maxOf { abs(it.toInt()) }
        val rmsBefore = AudioPcmDsp.computeRms(quiet)
        val rmsAfter = AudioPcmDsp.computeRms(normalized)
        assertTrue("Expected loudness boost: before=$rmsBefore after=$rmsAfter", rmsAfter > rmsBefore * 2.0)
        assertTrue("Expected ceiling below -1.5 dBTP (~27550), got $peak", peak <= 28_000)
    }

    @Test
    fun ownVoiceSmartSplitterSplitsIntoExactTargetSegmentCount() {
        val sr = 8_000
        val tone = ShortArray(sr) { i -> (sin(i * 0.1) * 12000).toInt().toShort() }
        val gap = ShortArray(sr / 2) { 0 } // 0.5s silence
        val full = tone + gap + tone + gap + tone
        val spans = OwnVoiceSmartSplitter.findSplitSpansMs(full, sampleRate = sr, expectedCount = 3)
        assertEquals(3, spans.size)
        assertTrue(spans[0].second <= spans[1].first)
        assertTrue(spans[1].second <= spans[2].first)
    }
}
