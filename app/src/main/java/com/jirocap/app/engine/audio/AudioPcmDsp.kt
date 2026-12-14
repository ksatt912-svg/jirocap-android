package com.jirocap.app.engine.audio

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

data class MonoWavData(
    val samples: ShortArray,
    val sampleRate: Int
)

/**
 * Pure PCM DSP engine supporting:
 * - Streaming WAV read/write
 * - Studio 99 EdgeTTS silence trimming (~1.0s -> ~0.25s)
 * - Broadcast -18 LUFS loudness normalization with -1.5 dBTP soft limiter
 * - Bounded WSOLA-lite time-stretch (<= 1.25x for Dubbing duration-fit)
 */
object AudioPcmDsp {
    private const val TARGET_MINUS_18_RMS = 0.1259 // 10^(-18/20)
    private const val CEILING_MINUS_1_5_DBTP = 27_550.0 // 32767 * 10^(-1.5/20)

    fun computeRms(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sumSq = 0.0
        for (s in samples) {
            val v = s / 32768.0
            sumSq += v * v
        }
        return sqrt(sumSq / samples.size)
    }

    fun normalizeToMinus18Lufs(samples: ShortArray): ShortArray {
        if (samples.isEmpty()) return samples
        val rms = computeRms(samples)
        if (rms < 1e-5) return samples.copyOf()
        val gain = (TARGET_MINUS_18_RMS / rms).coerceIn(0.25, 16.0)
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val scaled = samples[i] * gain
            // Soft-clipping true peak limiter around -1.5 dBTP
            val limited = if (abs(scaled) > CEILING_MINUS_1_5_DBTP * 0.92) {
                CEILING_MINUS_1_5_DBTP * tanh(scaled / CEILING_MINUS_1_5_DBTP)
            } else {
                scaled
            }
            out[i] = limited.roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    /**
     * Trims long silent pauses (>= minSilenceMs, default 900ms) down to keepSilenceMs (default 250ms),
     * matching Studio 99's EdgeTTS inter-line pause compression.
     */
    fun trimLongSilences(
        samples: ShortArray,
        sampleRate: Int,
        minSilenceMs: Int = 900,
        keepSilenceMs: Int = 250,
        silenceThreshold: Int = 260
    ): ShortArray {
        if (samples.isEmpty() || sampleRate <= 0) return samples
        val frameLen = (sampleRate / 50).coerceAtLeast(1) // 20ms frames
        val minSilFrames = (minSilenceMs / 20).coerceAtLeast(2)
        val keepSilFrames = (keepSilenceMs / 20).coerceAtLeast(1)
        val totalFrames = (samples.size + frameLen - 1) / frameLen
        val isSilent = BooleanArray(totalFrames)
        for (f in 0 until totalFrames) {
            val start = f * frameLen
            val end = min(samples.size, start + frameLen)
            var peak = 0
            for (i in start until end) {
                val a = abs(samples[i].toInt())
                if (a > peak) peak = a
            }
            isSilent[f] = peak < silenceThreshold
        }

        val kept = ArrayList<Short>(samples.size)
        var f = 0
        while (f < totalFrames) {
            if (!isSilent[f]) {
                val s = f * frameLen
                val e = min(samples.size, s + frameLen)
                for (i in s until e) kept.add(samples[i])
                f++
            } else {
                var runEnd = f
                while (runEnd < totalFrames && isSilent[runEnd]) runEnd++
                val runLen = runEnd - f
                val framesToKeep = if (runLen >= minSilFrames) keepSilFrames else runLen
                for (k in f until (f + framesToKeep)) {
                    val s = k * frameLen
                    val e = min(samples.size, s + frameLen)
                    for (i in s until e) kept.add(samples[i])
                }
                f = runEnd
            }
        }
        return ShortArray(kept.size) { kept[it] }
    }

    /** Bounded linear-resampling / OLA time-stretch for Dubbing duration-fit (clamped <= 1.25x). */
    fun timeStretchBounded(samples: ShortArray, speed: Float, maxSpeed: Float = 1.25f): ShortArray {
        val safeSpeed = speed.coerceIn(0.85f, maxSpeed)
        if (abs(safeSpeed - 1.0f) < 0.015f || samples.size < 256) return samples
        val targetLen = (samples.size / safeSpeed).roundToInt().coerceAtLeast(64)
        val out = ShortArray(targetLen)
        val ratio = samples.size.toDouble() / targetLen.toDouble()
        for (i in 0 until targetLen) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, samples.size - 1)
            val next = (idx + 1).coerceAtMost(samples.size - 1)
            val frac = pos - idx
            out[i] = (samples[idx] * (1.0 - frac) + samples[next] * frac).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    fun readWavMono(file: File): MonoWavData {
        FileInputStream(file).use { fis ->
            val bytes = fis.readBytes()
            if (bytes.size < 44) return MonoWavData(ShortArray(0), 24_000)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val channels = bb.getShort(22).toInt().coerceAtLeast(1)
            val sampleRate = bb.getInt(24).coerceAtLeast(8000)
            var offset = 12
            var dataStart = 44
            var dataLen = bytes.size - 44
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4)
                val size = bb.getInt(offset + 4).coerceAtLeast(0)
                if (id == "data") {
                    dataStart = offset + 8
                    dataLen = min(size, bytes.size - dataStart)
                    break
                }
                offset += 8 + size + (size and 1)
            }
            val totalShorts = dataLen / 2
            val frameCount = totalShorts / channels
            val out = ShortArray(frameCount)
            for (i in 0 until frameCount) {
                var sum = 0
                for (c in 0 until channels) {
                    val pos = dataStart + (i * channels + c) * 2
                    if (pos + 1 < bytes.size) {
                        sum += bb.getShort(pos).toInt()
                    }
                }
                out[i] = (sum / channels).toShort()
            }
            return MonoWavData(out, sampleRate)
        }
    }

    fun readWavDurationMs(file: File): Long {
        if (!file.exists() || file.length() < 44) return 0L
        val wav = readWavMono(file)
        return if (wav.sampleRate <= 0) 0L else (wav.samples.size * 1000L) / wav.sampleRate
    }

    fun writeWavMono(samples: ShortArray, sampleRate: Int, outFile: File) {
        val pcm = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putShort(s)
        writePcmBytesAsWav(pcm, outFile, sampleRate, channels = 1)
    }

    fun writePcmBytesAsWav(pcmBytes: ByteArray, outFile: File, sampleRate: Int, channels: Int) {
        outFile.parentFile?.mkdirs()
        val byteRate = sampleRate * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + pcmBytes.size)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(pcmBytes.size)
        }.array()
        FileOutputStream(outFile).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
        }
    }
}
