package com.jirocap.app.engine.audio

import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.WorkflowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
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
    fun ownVoiceSmartSplitterSplitsIntoExactTargetSegmentCountAndHandlesTightCuts() {
        val sr = 8_000
        val tone = ShortArray(sr) { i -> (sin(i * 0.1) * 12000).toInt().toShort() }
        val gap = ShortArray(sr / 2) { 0 } // 0.5s silence
        val full = tone + gap + tone + gap + tone
        val spans = OwnVoiceSmartSplitter.findSplitSpansMs(full, sampleRate = sr, expectedCount = 3)
        assertEquals(3, spans.size)
        assertTrue(spans[0].second <= spans[1].first)
        assertTrue(spans[1].second <= spans[2].first)

        // Regression test: very short audio with many segments must NOT throw IllegalArgumentException
        val tinyAudio = ShortArray(sr / 2) { i -> (sin(i * 0.1) * 10000).toInt().toShort() } // 500ms
        val tightSpans = OwnVoiceSmartSplitter.findSplitSpansMs(tinyAudio, sampleRate = sr, expectedCount = 12)
        assertEquals(12, tightSpans.size)
        assertEquals(0L, tightSpans.first().first)
        assertEquals(500L, tightSpans.last().second)
    }

    @Test
    fun streamingNarrationTrackBuilderResamples16kHzCueAndNormalizesMinus18Lufs() {
        val tmpDir = Files.createTempDirectory("jirocap_audio_test").toFile()
        try {
            val cue16k = File(tmpDir, "cue_16k.wav")
            val sr16 = 16_000
            val samples16 = ShortArray(sr16) { i -> (sin(i * 0.08) * 2000).toInt().toShort() } // 1.0s @ 16kHz
            AudioPcmDsp.writeWavMono(samples16, sr16, cue16k)

            val masterOut = File(tmpDir, "master_24k.wav")
            NarrationTrackBuilder.buildMasterTrack(
                mode = WorkflowMode.RECAP_TRANSLATE,
                placements = listOf(PlacedAudioCue("s1", 200L, 1200L, cue16k.absolutePath)),
                totalDurationMs = 2_000L,
                renderConfig = RenderConfigEntity("p1", normalizeMinus18Lufs = true),
                bgmWavFile = null,
                originalWavFile = null,
                outputWav = masterOut
            )
            val hdr = AudioPcmDsp.readWavHeader(masterOut)!!
            assertEquals(24_000, hdr.sampleRate)
            assertEquals(1, hdr.channels)
            assertTrue("Expected ~2000ms master WAV, got ${hdr.durationMs}", hdr.durationMs in 1950L..2050L)
            val rms = AudioPcmDsp.computeRms(AudioPcmDsp.readWavMono(masterOut).samples)
            assertTrue("Expected normalized loudness > 0.08, got $rms", rms > 0.08)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun vocalAttenuationSuppressesCenterVocalsWhilePreservingSideSignal() {
        val frames = 2000
        // Pure center vocal (L == R)
        val centerStereo = ShortArray(frames * 2) { idx ->
            val f = idx / 2
            (sin(f * 0.35) * 15000).toInt().toShort()
        }
        // Pure stereo side SFX (L == -R)
        val sideStereo = ShortArray(frames * 2) { idx ->
            val f = idx / 2
            val v = (sin(f * 0.35) * 15000).toInt()
            (if (idx % 2 == 0) v else -v).toShort()
        }
        val centerOut = VocalAttenuationDsp.attenuateStereoCenterVocals(centerStereo, vocalSuppression = 0.85f)
        val sideOut = VocalAttenuationDsp.attenuateStereoCenterVocals(sideStereo, vocalSuppression = 0.85f)
        assertTrue(
            "Center vocal should be strongly attenuated compared to stereo side",
            AudioPcmDsp.computeRms(centerOut) < AudioPcmDsp.computeRms(sideOut) * 0.35
        )
    }
}
