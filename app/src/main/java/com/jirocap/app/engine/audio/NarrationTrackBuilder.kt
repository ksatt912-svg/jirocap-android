package com.jirocap.app.engine.audio

import com.jirocap.app.data.local.DubAudioMixMode
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.WorkflowMode
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

data class PlacedAudioCue(
    val segmentId: String,
    val outStartMs: Long,
    val outEndMs: Long,
    val audioPath: String
)

/**
 * Builds the master synchronized narration/dubbing WAV track (24kHz mono),
 * applying bounded Dubbing duration-fit (<=1.25x), optional BGM ducking, and -18 LUFS normalization.
 */
object NarrationTrackBuilder {
    private const val SAMPLE_RATE = 24_000

    fun buildMasterTrack(
        mode: WorkflowMode,
        placements: List<PlacedAudioCue>,
        totalDurationMs: Long,
        renderConfig: RenderConfigEntity,
        bgmWavFile: File?,
        originalWavFile: File?,
        outputWav: File
    ): File {
        val totalSamples = ((totalDurationMs.coerceAtLeast(1000L) * SAMPLE_RATE) / 1000L).toInt()
        val mix = FloatArray(totalSamples)
        val speechActive = BooleanArray(totalSamples)

        // 1. Place all TTS narration/dubbing cues
        for (cue in placements) {
            val file = File(cue.audioPath)
            if (!file.exists()) continue
            val wav = AudioPcmDsp.readWavMono(file)
            if (wav.samples.isEmpty()) continue
            val slotMs = (cue.outEndMs - cue.outStartMs).coerceAtLeast(250L)
            val rawDurMs = (wav.samples.size * 1000L) / wav.sampleRate.coerceAtLeast(1)
            val fitted = if (mode == WorkflowMode.DUBBING && rawDurMs > slotMs) {
                val neededSpeed = rawDurMs.toFloat() / slotMs.toFloat()
                AudioPcmDsp.timeStretchBounded(wav.samples, neededSpeed, maxSpeed = 1.25f)
            } else {
                wav.samples
            }
            val startSample = ((cue.outStartMs * SAMPLE_RATE) / 1000L).toInt().coerceIn(0, totalSamples - 1)
            val copyCount = min(fitted.size, totalSamples - startSample)
            for (i in 0 until copyCount) {
                mix[startSample + i] += fitted[i].toFloat()
                speechActive[startSample + i] = true
            }
        }

        // 2. Mix original audio (if Dubbing vocal-duck or Recap original volume > 0)
        val origGain = when {
            mode == WorkflowMode.DUBBING && renderConfig.dubMixModeId == DubAudioMixMode.MUTE_ORIGINAL.id -> 0f
            mode == WorkflowMode.DUBBING -> 0.35f
            else -> renderConfig.originalAudioVolume.coerceIn(0f, 1f)
        }
        if (origGain > 0.01f && originalWavFile != null && originalWavFile.exists()) {
            val orig = AudioPcmDsp.readWavMono(originalWavFile).samples
            val len = min(orig.size, totalSamples)
            for (i in 0 until len) {
                val duck = if (speechActive[i]) 0.28f else 1.0f
                mix[i] += orig[i] * origGain * duck
            }
        }

        // 3. Loop & duck optional BGM track
        val bgmGain = renderConfig.bgmVolume.coerceIn(0f, 1f)
        if (bgmGain > 0.01f && bgmWavFile != null && bgmWavFile.exists()) {
            val bgm = AudioPcmDsp.readWavMono(bgmWavFile).samples
            if (bgm.isNotEmpty()) {
                for (i in 0 until totalSamples) {
                    val duck = if (speechActive[i]) 0.30f else 1.0f
                    mix[i] += bgm[i % bgm.size] * bgmGain * duck
                }
            }
        }

        val rawOut = ShortArray(totalSamples) { i ->
            mix[i].roundToInt().coerceIn(-32767, 32767).toShort()
        }
        val finalOut = if (renderConfig.normalizeMinus18Lufs) {
            AudioPcmDsp.normalizeToMinus18Lufs(rawOut)
        } else {
            rawOut
        }
        AudioPcmDsp.writeWavMono(finalOut, SAMPLE_RATE, outputWav)
        return outputWav
    }
}
