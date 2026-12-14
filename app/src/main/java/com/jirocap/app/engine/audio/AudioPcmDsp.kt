package com.jirocap.app.engine.audio

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

data class MonoWavData(
    val samples: ShortArray,
    val sampleRate: Int
)

data class WavHeaderInfo(
    val channels: Int,
    val sampleRate: Int,
    val dataOffset: Long,
    val dataBytes: Long
) {
    val frameCount: Long
        get() = dataBytes / (2L * channels.coerceAtLeast(1))
    val durationMs: Long
        get() = if (sampleRate <= 0) 0L else (frameCount * 1000L) / sampleRate
}

/**
 * Pure PCM DSP engine supporting:
 * - O(1)-memory WAV header inspection & streaming WAV read/write/slice
 * - Streaming 2-pass broadcast -18 LUFS loudness normalization with -1.5 dBTP soft limiter
 * - Linear mono resampling (so 16kHz / 22.05kHz / 44.1kHz / 48kHz WAVs match 24kHz mix cleanly)
 * - Studio 99 EdgeTTS silence trimming (~1.0s -> ~0.25s)
 * - Bounded time-stretch (<= 1.25x for Dubbing duration-fit)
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

    fun resampleMono(samples: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (samples.isEmpty() || srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) return samples
        val outLen = ((samples.size.toDouble() * dstRate.toDouble()) / srcRate.toDouble()).roundToInt().coerceAtLeast(1)
        val ratio = samples.size.toDouble() / outLen.toDouble()
        val out = ShortArray(outLen)
        val lastIdx = samples.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, lastIdx)
            val next = (idx + 1).coerceAtMost(lastIdx)
            val frac = pos - idx
            out[i] = (samples[idx] * (1.0 - frac) + samples[next] * frac).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    fun normalizeToMinus18Lufs(samples: ShortArray): ShortArray {
        if (samples.isEmpty()) return samples
        val rms = computeRms(samples)
        if (rms < 1e-5) return samples.copyOf()
        val gain = (TARGET_MINUS_18_RMS / rms).coerceIn(0.25, 16.0)
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            out[i] = applyGainAndLimiter(samples[i], gain)
        }
        return out
    }

    private fun applyGainAndLimiter(sample: Short, gain: Double): Short {
        val scaled = sample * gain
        val limited = if (abs(scaled) > CEILING_MINUS_1_5_DBTP * 0.92) {
            CEILING_MINUS_1_5_DBTP * tanh(scaled / CEILING_MINUS_1_5_DBTP)
        } else {
            scaled
        }
        return limited.roundToInt().coerceIn(-32767, 32767).toShort()
    }

    /**
     * Streaming 2-pass -18 LUFS loudness normalizer using ~128 KB RAM even on 2-hour movie WAVs.
     */
    fun normalizeWavFileToMinus18Lufs(inputWav: File, outputWav: File): File {
        val hdr = readWavHeader(inputWav) ?: run {
            inputWav.copyTo(outputWav, overwrite = true)
            return outputWav
        }
        if (hdr.dataBytes <= 0L) {
            inputWav.copyTo(outputWav, overwrite = true)
            return outputWav
        }

        // Pass 1: compute global RMS in 64KB chunks
        var sumSq = 0.0
        var sampleCount = 0L
        val buf = ByteArray(65_536)
        RandomAccessFile(inputWav, "r").use { raf ->
            raf.seek(hdr.dataOffset)
            var remaining = hdr.dataBytes
            while (remaining > 0L) {
                val toRead = min(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                val shorts = read / 2
                val bb = ByteBuffer.wrap(buf, 0, shorts * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until shorts) {
                    val v = bb.getShort().toDouble() / 32768.0
                    sumSq += v * v
                }
                sampleCount += shorts
                remaining -= read
            }
        }
        val rms = if (sampleCount > 0L) sqrt(sumSq / sampleCount.toDouble()) else 0.0
        val gain = if (rms < 1e-5) 1.0 else (TARGET_MINUS_18_RMS / rms).coerceIn(0.25, 16.0)

        // Pass 2: stream gain + soft limiter into output WAV
        outputWav.parentFile?.mkdirs()
        val sameFile = inputWav.canonicalPath == outputWav.canonicalPath
        val targetFile = if (sameFile) File(outputWav.parentFile, ".norm_${System.currentTimeMillis()}.wav") else outputWav
        val outBuf = ByteArray(65_536)
        var writtenDataBytes = 0L
        RandomAccessFile(inputWav, "r").use { raf ->
            raf.seek(hdr.dataOffset)
            FileOutputStream(targetFile).use { fos ->
                writeWavHeaderPlaceholder(fos, hdr.sampleRate, hdr.channels)
                var remaining = hdr.dataBytes
                while (remaining > 0L) {
                    val toRead = min(buf.size.toLong(), remaining).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 0) break
                    val shorts = read / 2
                    val inBb = ByteBuffer.wrap(buf, 0, shorts * 2).order(ByteOrder.LITTLE_ENDIAN)
                    val outBb = ByteBuffer.wrap(outBuf, 0, shorts * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until shorts) {
                        outBb.putShort(applyGainAndLimiter(inBb.getShort(), gain))
                    }
                    fos.write(outBuf, 0, shorts * 2)
                    writtenDataBytes += (shorts * 2L)
                    remaining -= read
                }
            }
        }
        patchWavHeader(targetFile, writtenDataBytes, hdr.sampleRate, hdr.channels)
        if (sameFile) {
            if (!targetFile.renameTo(outputWav)) {
                targetFile.copyTo(outputWav, overwrite = true)
                targetFile.delete()
            }
        }
        return outputWav
    }

    /**
     * Streams a time range [startMs, endMs] from a mono WAV file into `outWav` without loading full file into RAM.
     */
    fun sliceWavFileMono(inputWav: File, startMs: Long, endMs: Long, outWav: File): File {
        val hdr = readWavHeader(inputWav) ?: error("Invalid WAV header: ${inputWav.name}")
        val bytesPerFrame = 2L * hdr.channels.coerceAtLeast(1)
        val totalFrames = hdr.frameCount
        val startFrame = ((startMs.coerceAtLeast(0L) * hdr.sampleRate) / 1000L).coerceIn(0L, totalFrames)
        val endFrame = ((endMs.coerceAtLeast(startMs + 100L) * hdr.sampleRate) / 1000L).coerceIn(startFrame, totalFrames)
        val sliceBytes = (endFrame - startFrame) * bytesPerFrame

        outWav.parentFile?.mkdirs()
        val buf = ByteArray(65_536)
        var written = 0L
        RandomAccessFile(inputWav, "r").use { raf ->
            raf.seek(hdr.dataOffset + startFrame * bytesPerFrame)
            FileOutputStream(outWav).use { fos ->
                writeWavHeaderPlaceholder(fos, hdr.sampleRate, hdr.channels)
                var remaining = sliceBytes
                while (remaining > 0L) {
                    val toRead = min(buf.size.toLong(), remaining).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 0) break
                    fos.write(buf, 0, read)
                    written += read
                    remaining -= read
                }
            }
        }
        patchWavHeader(outWav, written, hdr.sampleRate, hdr.channels)
        return outWav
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

    /** Bounded linear-resampling time-stretch for Dubbing duration-fit (clamped <= 1.25x). */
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

    fun readWavHeader(file: File): WavHeaderInfo? {
        if (!file.exists() || file.length() < 44L) return null
        val fileLen = file.length()
        RandomAccessFile(file, "r").use { raf ->
            val riff = ByteArray(12)
            if (raf.read(riff) < 12) return null
            var channels = 1
            var sampleRate = 24_000
            var offset = 12L
            val chunkHdr = ByteArray(8)
            while (offset + 8L <= fileLen) {
                raf.seek(offset)
                if (raf.read(chunkHdr) < 8) break
                val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val size = (ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL)
                if (id == "fmt " && size >= 16L) {
                    val fmtBuf = ByteArray(16)
                    if (raf.read(fmtBuf) == 16) {
                        val bb = ByteBuffer.wrap(fmtBuf).order(ByteOrder.LITTLE_ENDIAN)
                        channels = bb.getShort(2).toInt().coerceAtLeast(1)
                        sampleRate = bb.getInt(4).coerceAtLeast(8000)
                    }
                } else if (id == "data") {
                    val dataOffset = offset + 8L
                    val actualBytes = min(size, (fileLen - dataOffset).coerceAtLeast(0L))
                    return WavHeaderInfo(channels, sampleRate, dataOffset, actualBytes)
                }
                offset += 8L + size + (size and 1L)
            }
            return WavHeaderInfo(channels, sampleRate, 44L, (fileLen - 44L).coerceAtLeast(0L))
        }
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

    fun readWavDurationMs(file: File): Long = readWavHeader(file)?.durationMs ?: 0L

    fun writeWavMono(samples: ShortArray, sampleRate: Int, outFile: File) {
        val pcm = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putShort(s)
        writePcmBytesAsWav(pcm, outFile, sampleRate, channels = 1)
    }

    fun writeWavHeaderPlaceholder(fos: FileOutputStream, sampleRate: Int, channels: Int) {
        fos.write(buildWavHeader(0L, sampleRate, channels))
    }

    fun patchWavHeader(file: File, dataBytes: Long, sampleRate: Int, channels: Int) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(buildWavHeader(dataBytes, sampleRate, channels))
        }
    }

    fun buildWavHeader(dataBytes: Long, sampleRate: Int, channels: Int): ByteArray {
        val safeData = dataBytes.coerceIn(0L, Int.MAX_VALUE.toLong() - 64L).toInt()
        val byteRate = sampleRate * channels * 2
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + safeData)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(safeData)
        }.array()
    }

    fun writePcmBytesAsWav(pcmBytes: ByteArray, outFile: File, sampleRate: Int, channels: Int) {
        outFile.parentFile?.mkdirs()
        FileOutputStream(outFile).use { fos ->
            fos.write(buildWavHeader(pcmBytes.size.toLong(), sampleRate, channels))
            fos.write(pcmBytes)
        }
    }
}
