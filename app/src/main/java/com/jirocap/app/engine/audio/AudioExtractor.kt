package com.jirocap.app.engine.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AudioExtractor {
    suspend fun decodeAudioToMonoWav(
        inputFile: File,
        outputWav: File,
        targetSampleRate: Int = 24_000,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE
    ): File = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val pcmOut = ByteArrayOutputStream()
        var srcRate = targetSampleRate
        var srcChannels = 1
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    extractor.selectTrack(i)
                    codec = MediaCodec.createDecoderByType(mime)
                    codec.configure(fmt, null, null, 0)
                    codec.start()
                    break
                }
            }
            if (audioTrack < 0 || codec == null) {
                AudioPcmDsp.writeWavMono(ShortArray(targetSampleRate / 2), targetSampleRate, outputWav)
                return@withContext outputWav
            }
            if (startMs > 0L) {
                extractor.seekTo(startMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        val ptsUs = extractor.sampleTime
                        if (sampleSize < 0 || (endMs < Long.MAX_VALUE && ptsUs > endMs * 1000L)) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                if (outIdx >= 0) {
                    if (info.size > 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }
        val raw = pcmOut.toByteArray()
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val totalShorts = raw.size / 2
        val frames = totalShorts / srcChannels.coerceAtLeast(1)
        val mono = ShortArray(frames)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until srcChannels.coerceAtLeast(1)) {
                sum += bb.getShort((i * srcChannels + c) * 2).toInt()
            }
            mono[i] = (sum / srcChannels.coerceAtLeast(1)).toShort()
        }
        val resampled = if (srcRate == targetSampleRate || mono.isEmpty()) {
            mono
        } else {
            val outLen = ((mono.size.toDouble() * targetSampleRate) / srcRate).toInt().coerceAtLeast(1)
            val ratio = mono.size.toDouble() / outLen
            ShortArray(outLen) { i ->
                val idx = (i * ratio).toInt().coerceIn(0, mono.size - 1)
                mono[idx]
            }
        }
        AudioPcmDsp.writeWavMono(resampled, targetSampleRate, outputWav)
        outputWav
    }
}
