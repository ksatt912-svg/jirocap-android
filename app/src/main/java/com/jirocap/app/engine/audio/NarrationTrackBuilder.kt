package com.jirocap.app.engine.audio

import com.jirocap.app.data.local.DubAudioMixMode
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.engine.ai.HttpClientProvider
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PlacedAudioCue(
    val segmentId: String,
    val outStartMs: Long,
    val outEndMs: Long,
    val audioPath: String
)

/**
 * Windowed streaming master narration/dubbing WAV track builder (24kHz mono).
 * Streams in 10-second windows (~2 MB RAM even on 2-hour movies), caches decoded cues across
 * adjacent window boundaries, resamples any non-24kHz input WAV cleanly, applies bounded
 * Dubbing duration-fit (<=1.25x), ducks original/BGM audio, writes atomically, and runs
 * 2-pass streaming -18 LUFS normalization.
 */
object NarrationTrackBuilder {
    const val SAMPLE_RATE = 24_000
    private const val WINDOW_SAMPLES = SAMPLE_RATE * 10 // 10 seconds per chunk

    private data class PreparedCueWindow(
        val startSample: Long,
        val endSample: Long,
        val slotMs: Long,
        val file: File
    )

    fun buildMasterTrack(
        mode: WorkflowMode,
        placements: List<PlacedAudioCue>,
        totalDurationMs: Long,
        renderConfig: RenderConfigEntity,
        bgmWavFile: File?,
        originalWavFile: File?,
        outputWav: File
    ): File {
        outputWav.parentFile?.mkdirs()
        val totalSamples = ((totalDurationMs.coerceAtLeast(1000L) * SAMPLE_RATE) / 1000L)
        val rawMixFile = File(outputWav.parentFile, ".raw_master_${System.nanoTime()}.wav")

        // Index cue sample spans (lightweight metadata only; no PCM loaded until its window)
        val indexedCues = placements.mapNotNull { cue ->
            val f = File(cue.audioPath)
            if (!f.exists()) return@mapNotNull null
            val hdr = AudioPcmDsp.readWavHeader(f) ?: return@mapNotNull null
            val cueDurMs = hdr.durationMs.coerceAtLeast(100L)
            val startS = ((cue.outStartMs.coerceAtLeast(0L) * SAMPLE_RATE) / 1000L)
            val slotMs = (cue.outEndMs - cue.outStartMs).coerceAtLeast(250L)
            val effectiveDurMs = if (mode == WorkflowMode.DUBBING && cueDurMs > slotMs) {
                val maxSpeedDur = (cueDurMs / 1.25).toLong().coerceAtLeast(slotMs)
                max(slotMs, maxSpeedDur)
            } else {
                cueDurMs
            }
            val endS = startS + ((effectiveDurMs * SAMPLE_RATE) / 1000L) + 128L
            PreparedCueWindow(startS, endS, slotMs, f)
        }

        val origGain = when {
            mode == WorkflowMode.DUBBING && renderConfig.dubMixModeId == DubAudioMixMode.MUTE_ORIGINAL.id -> 0f
            mode == WorkflowMode.DUBBING && renderConfig.dubMixModeId == DubAudioMixMode.VOCAL_ATTENUATE_DUCK.id -> 0.50f
            mode == WorkflowMode.DUBBING -> 0.38f
            else -> renderConfig.originalAudioVolume.coerceIn(0f, 1f)
        }
        val origHeader = if (origGain > 0.01f && originalWavFile != null && originalWavFile.exists()) {
            AudioPcmDsp.readWavHeader(originalWavFile)
        } else null
        val origRaf = if (origHeader != null && originalWavFile != null) RandomAccessFile(originalWavFile, "r") else null

        val bgmGain = renderConfig.bgmVolume.coerceIn(0f, 1f)
        val bgmHeader = if (bgmGain > 0.01f && bgmWavFile != null && bgmWavFile.exists()) {
            AudioPcmDsp.readWavHeader(bgmWavFile)
        } else null
        val bgmRaf = if (bgmHeader != null && bgmWavFile != null) RandomAccessFile(bgmWavFile, "r") else null

        var writtenDataBytes = 0L
        // Cache decoded & fitted cue across adjacent 10s window boundaries to avoid repeated disk I/O + stretch
        var lastDecodedCue: PreparedCueWindow? = null
        var lastDecodedSamples: ShortArray? = null

        try {
            FileOutputStream(rawMixFile).use { fos ->
                AudioPcmDsp.writeWavHeaderPlaceholder(fos, SAMPLE_RATE, channels = 1)
                val mix = FloatArray(WINDOW_SAMPLES)
                val speechActive = BooleanArray(WINDOW_SAMPLES)
                val outBytes = ByteArray(WINDOW_SAMPLES * 2)

                var winStart = 0L
                while (winStart < totalSamples) {
                    val winLen = min(WINDOW_SAMPLES.toLong(), totalSamples - winStart).toInt()
                    val winEnd = winStart + winLen
                    mix.fill(0f, 0, winLen)
                    speechActive.fill(false, 0, winLen)

                    // 1. Mix cues overlapping [winStart, winEnd)
                    for (cue in indexedCues) {
                        if (cue.endSample <= winStart || cue.startSample >= winEnd) continue
                        val fitted = if (lastDecodedCue === cue && lastDecodedSamples != null) {
                            lastDecodedSamples!!
                        } else {
                            val wav = AudioPcmDsp.readWavMono(cue.file)
                            if (wav.samples.isEmpty()) continue
                            val resampled = if (wav.sampleRate != SAMPLE_RATE) {
                                AudioPcmDsp.resampleMono(wav.samples, wav.sampleRate, SAMPLE_RATE)
                            } else {
                                wav.samples
                            }
                            val rawDurMs = (resampled.size * 1000L) / SAMPLE_RATE
                            val stretched = if (mode == WorkflowMode.DUBBING && rawDurMs > cue.slotMs) {
                                val neededSpeed = rawDurMs.toFloat() / cue.slotMs.toFloat()
                                AudioPcmDsp.timeStretchBounded(resampled, neededSpeed, maxSpeed = 1.25f)
                            } else {
                                resampled
                            }
                            lastDecodedCue = cue
                            lastDecodedSamples = stretched
                            stretched
                        }

                        val overlapStart = max(winStart, cue.startSample)
                        val overlapEnd = min(winEnd, cue.startSample + fitted.size.toLong())
                        if (overlapEnd > overlapStart) {
                            val srcOff = (overlapStart - cue.startSample).toInt()
                            val dstOff = (overlapStart - winStart).toInt()
                            val count = (overlapEnd - overlapStart).toInt()
                            for (i in 0 until count) {
                                mix[dstOff + i] += fitted[srcOff + i].toFloat()
                                speechActive[dstOff + i] = true
                            }
                        }
                    }

                    // 2. Mix original audio window (streaming from disk + resampling if needed)
                    if (origRaf != null && origHeader != null) {
                        val origSlice = readMonoWindowResampled(origRaf, origHeader, winStart, winLen, loop = false)
                        val len = min(origSlice.size, winLen)
                        for (i in 0 until len) {
                            val duck = if (speechActive[i]) 0.24f else 1.0f
                            mix[i] += origSlice[i] * origGain * duck
                        }
                    }

                    // 3. Mix looping BGM window (streaming from disk + resampling if needed)
                    if (bgmRaf != null && bgmHeader != null && bgmHeader.frameCount > 0L) {
                        val bgmSlice = readMonoWindowResampled(bgmRaf, bgmHeader, winStart, winLen, loop = true)
                        val len = min(bgmSlice.size, winLen)
                        for (i in 0 until len) {
                            val duck = if (speechActive[i]) 0.30f else 1.0f
                            mix[i] += bgmSlice[i] * bgmGain * duck
                        }
                    }

                    val bb = ByteBuffer.wrap(outBytes, 0, winLen * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until winLen) {
                        bb.putShort(mix[i].roundToInt().coerceIn(-32767, 32767).toShort())
                    }
                    fos.write(outBytes, 0, winLen * 2)
                    writtenDataBytes += (winLen * 2L)
                    winStart = winEnd
                }
            }
            AudioPcmDsp.patchWavHeader(rawMixFile, writtenDataBytes, SAMPLE_RATE, channels = 1)

            if (renderConfig.normalizeMinus18Lufs) {
                HttpClientProvider.writeToFileAtomically(outputWav) { tmpNorm ->
                    AudioPcmDsp.normalizeWavFileToMinus18Lufs(rawMixFile, tmpNorm)
                }
            } else {
                HttpClientProvider.atomicMoveOrReplace(rawMixFile, outputWav)
            }
        } finally {
            runCatching { origRaf?.close() }
            runCatching { bgmRaf?.close() }
            if (rawMixFile.exists()) {
                runCatching { rawMixFile.delete() }
            }
        }
        return outputWav
    }

    private fun readMonoWindowResampled(
        raf: RandomAccessFile,
        hdr: WavHeaderInfo,
        outStartSample: Long,
        outLen: Int,
        loop: Boolean
    ): ShortArray {
        val totalSrcFrames = hdr.frameCount
        if (totalSrcFrames <= 0L || outLen <= 0) return ShortArray(0)
        val ch = hdr.channels.coerceAtLeast(1)
        val bytesPerFrame = 2 * ch
        val srcStartFrame = (outStartSample * hdr.sampleRate.toLong()) / SAMPLE_RATE.toLong()
        val srcNeedFrames = max(1, ((outLen.toLong() * hdr.sampleRate.toLong()) / SAMPLE_RATE.toLong()).toInt())

        val rawMono = ShortArray(srcNeedFrames)
        var filled = 0
        var cursorFrame = if (loop) (srcStartFrame % totalSrcFrames) else srcStartFrame
        val ioBuf = ByteArray(32_768)

        while (filled < srcNeedFrames) {
            if (cursorFrame >= totalSrcFrames) {
                if (loop) cursorFrame = 0L else break
            }
            val avail = (totalSrcFrames - cursorFrame).coerceAtLeast(0L)
            val wantFrames = min(
                (srcNeedFrames - filled).toLong(),
                min(avail, (ioBuf.size / bytesPerFrame).toLong())
            ).toInt()
            if (wantFrames <= 0) break
            raf.seek(hdr.dataOffset + cursorFrame * bytesPerFrame)
            val readBytes = raf.read(ioBuf, 0, wantFrames * bytesPerFrame)
            if (readBytes <= 0) break
            val readFrames = readBytes / bytesPerFrame
            val bb = ByteBuffer.wrap(ioBuf, 0, readFrames * bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until readFrames) {
                var sum = 0
                for (c in 0 until ch) sum += bb.getShort().toInt()
                rawMono[filled++] = (sum / ch).toShort()
            }
            cursorFrame += readFrames
        }

        if (filled == 0) return ShortArray(0)
        val trimmed = if (filled == rawMono.size) rawMono else rawMono.copyOf(filled)
        return if (hdr.sampleRate == SAMPLE_RATE) {
            trimmed
        } else {
            AudioPcmDsp.resampleMono(trimmed, hdr.sampleRate, SAMPLE_RATE)
        }
    }
}
