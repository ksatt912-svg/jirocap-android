package com.jirocap.app.engine.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Streaming MediaExtractor + MediaCodec PCM audio decoder.
 * Writes directly to WAV on disk in constant ~64 KB memory (safe for 2-hour movies),
 * with optional stereo center-channel vocal attenuation (VocalAttenuationDsp) for Dubbing mode.
 */
object AudioExtractor {
    suspend fun decodeAudioToMonoWav(
        inputFile: File,
        outputWav: File,
        targetSampleRate: Int = 24_000,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE,
        attenuateVocals: Boolean = false
    ): File = withContext(Dispatchers.IO) {
        outputWav.parentFile?.mkdirs()
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var srcRate = targetSampleRate
        var srcChannels = 1
        var writtenBytes = 0L

        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                    srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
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

            FileOutputStream(outputWav).use { fos ->
                AudioPcmDsp.writeWavHeaderPlaceholder(fos, targetSampleRate, channels = 1)
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var lowPassState = 0f
                var resamplePhase = 0.0
                var lastSample: Short = 0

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
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    } else if (outIdx >= 0) {
                        if (info.size > 0 && (info.presentationTimeUs >= startMs * 1000L - 50_000L)) {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)

                            val bb = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
                            val frames = (chunk.size / 2) / srcChannels
                            if (frames > 0) {
                                val mono = if (attenuateVocals && srcChannels >= 2) {
                                    val stereo = ShortArray(frames * 2)
                                    for (f in 0 until frames) {
                                        stereo[f * 2] = bb.getShort((f * srcChannels) * 2)
                                        stereo[f * 2 + 1] = bb.getShort((f * srcChannels + 1) * 2)
                                    }
                                    val (attenuated, nextLp) = VocalAttenuationDsp.attenuateStereoCenterVocalsStateful(
                                        stereo,
                                        vocalSuppression = 0.85f,
                                        initialLowPass = lowPassState
                                    )
                                    lowPassState = nextLp
                                    attenuated
                                } else {
                                    ShortArray(frames) { f ->
                                        var sum = 0
                                        for (c in 0 until srcChannels) {
                                            sum += bb.getShort((f * srcChannels + c) * 2).toInt()
                                        }
                                        (sum / srcChannels).toShort()
                                    }
                                }

                                // Stream-resample mono chunk from srcRate -> targetSampleRate
                                val resampled: ShortArray
                                if (srcRate == targetSampleRate) {
                                    resampled = mono
                                } else {
                                    val step = srcRate.toDouble() / targetSampleRate.toDouble()
                                    val outList = ArrayList<Short>(((frames / step) + 2).toInt().coerceAtLeast(1))
                                    var pos = resamplePhase
                                    while (pos < frames) {
                                        val i0 = pos.toInt()
                                        val frac = pos - i0
                                        val s0 = if (i0 < 0) lastSample.toDouble() else mono[i0].toDouble()
                                        val s1 = if (i0 + 1 < frames) mono[i0 + 1].toDouble() else mono[frames - 1].toDouble()
                                        outList.add((s0 * (1.0 - frac) + s1 * frac).roundToInt().coerceIn(-32767, 32767).toShort())
                                        pos += step
                                    }
                                    resamplePhase = pos - frames
                                    lastSample = mono[frames - 1]
                                    resampled = ShortArray(outList.size) { outList[it] }
                                }

                                if (resampled.isNotEmpty()) {
                                    val outBytes = ByteArray(resampled.size * 2)
                                    val outBb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
                                    for (s in resampled) outBb.putShort(s)
                                    fos.write(outBytes)
                                    writtenBytes += outBytes.size
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }

        if (writtenBytes == 0L) {
            AudioPcmDsp.writeWavMono(ShortArray(targetSampleRate / 2), targetSampleRate, outputWav)
        } else {
            AudioPcmDsp.patchWavHeader(outputWav, writtenBytes, targetSampleRate, channels = 1)
        }
        outputWav
    }
}
