package com.jirocap.app.engine.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Streaming MediaExtractor + MediaCodec PCM audio decoder & compact AAC/M4A extractor.
 * Writes directly to WAV/M4A via atomic `.tmp` rename in constant ~64 KB memory (safe for 2-hour movies),
 * with pause/cancellation checks, codec stall guards, and optional stereo vocal attenuation.
 */
object AudioExtractor {
    internal const val MAX_STALL_ITERATIONS = 4_000

    suspend fun decodeAudioToMonoWav(
        inputFile: File,
        outputWav: File,
        targetSampleRate: Int = 24_000,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE,
        attenuateVocals: Boolean = false,
        allowEmptySilenceFallback: Boolean = true
    ): File = withContext(Dispatchers.IO) {
        outputWav.parentFile?.mkdirs()
        HttpClientProvider.writeToFileAtomically(outputWav) { tmpWav ->
            decodeAudioToMonoWavRaw(
                inputFile = inputFile,
                tmpWav = tmpWav,
                targetSampleRate = targetSampleRate,
                startMs = startMs,
                endMs = endMs,
                attenuateVocals = attenuateVocals,
                allowEmptySilenceFallback = allowEmptySilenceFallback
            )
        }
        outputWav
    }

    private suspend fun decodeAudioToMonoWavRaw(
        inputFile: File,
        tmpWav: File,
        targetSampleRate: Int,
        startMs: Long,
        endMs: Long,
        attenuateVocals: Boolean,
        allowEmptySilenceFallback: Boolean
    ) {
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
                if (!allowEmptySilenceFallback) {
                    error("Audio decode failed: no audio track in ${inputFile.name}")
                }
                AudioPcmDsp.writeWavMono(ShortArray(targetSampleRate / 2), targetSampleRate, tmpWav)
                return
            }
            if (startMs > 0L) {
                extractor.seekTo(startMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            FileOutputStream(tmpWav).use { fos ->
                AudioPcmDsp.writeWavHeaderPlaceholder(fos, targetSampleRate, channels = 1)
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var lowPassState = 0f
                var resamplePhase = 0.0
                var lastSample: Short = 0
                var stallCount = 0
                var loopIter = 0

                while (!outputDone) {
                    if ((loopIter++ and 31) == 0) {
                        currentCoroutineContext().ensureActive()
                        TaskPauseController.awaitIfPaused()
                    }
                    var progressed = false

                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            progressed = true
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
                        progressed = true
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    } else if (outIdx >= 0) {
                        progressed = true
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

                    if (progressed) {
                        stallCount = 0
                    } else if (++stallCount >= MAX_STALL_ITERATIONS) {
                        DiagnosticsLogger.warn(
                            "AudioExtractor",
                            "Decoder stalled after $MAX_STALL_ITERATIONS idle cycles on ${inputFile.name}; finalizing partial WAV (${writtenBytes / 1024} KB)"
                        )
                        outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }

        if (writtenBytes == 0L) {
            if (!allowEmptySilenceFallback) {
                error("Audio decode produced 0 PCM bytes from ${inputFile.name}")
            }
            AudioPcmDsp.writeWavMono(ShortArray(targetSampleRate / 2), targetSampleRate, tmpWav)
        } else {
            AudioPcmDsp.patchWavHeader(tmpWav, writtenBytes, targetSampleRate, channels = 1)
        }
    }

    /**
     * Extracts a compact compressed `.m4a` (AAC) audio clip for `[startMs, endMs]` (turning a 5-min
     * 9.6 MB WAV into ~1.5-1.8 MB `.m4a` for low-heap Gemini multimodal uploads).
     * Uses fast lossless remux when source audio is already AAC, or mono AAC MediaCodec encoding
     * from WAV/other inputs. Returns null if AAC extraction is unavailable so callers can fall back to WAV.
     */
    suspend fun extractAudioToM4a(
        inputFile: File,
        outputM4a: File,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE,
        bitrateBps: Int = 48_000,
        targetSampleRate: Int = 16_000
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            HttpClientProvider.writeToFileAtomically(outputM4a) { tmpM4a ->
                if (!tryRemuxAacTrack(inputFile, tmpM4a, startMs, endMs)) {
                    encodeMonoWavToAacM4a(
                        inputFile = inputFile,
                        tmpM4a = tmpM4a,
                        startMs = startMs,
                        endMs = endMs,
                        bitrateBps = bitrateBps,
                        targetSampleRate = targetSampleRate
                    )
                }
            }
            outputM4a.takeIf { it.exists() && it.length() > 128L }
        }.onFailure { err ->
            DiagnosticsLogger.warn("AudioExtractor", "M4A extraction fallback to WAV: ${err.message}")
        }.getOrNull()
    }

    private suspend fun tryRemuxAacTrack(
        inputFile: File,
        tmpM4a: File,
        startMs: Long,
        endMs: Long
    ): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    audioTrack = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrack < 0 || audioFormat == null) return false

            extractor.selectTrack(audioTrack)
            if (startMs > 0L) {
                extractor.seekTo(startMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            muxer = MediaMuxer(tmpM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            val maxInput = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(65_536, 1_048_576)
            } else 262_144
            val buffer = ByteBuffer.allocate(maxInput)
            val info = MediaCodec.BufferInfo()
            var basePtsUs = -1L
            var sampleCount = 0

            while (true) {
                if ((sampleCount++ and 63) == 0) {
                    currentCoroutineContext().ensureActive()
                    TaskPauseController.awaitIfPaused()
                }
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val ptsUs = extractor.sampleTime
                if (endMs < Long.MAX_VALUE && ptsUs > endMs * 1000L) break
                if (ptsUs >= startMs * 1000L - 50_000L) {
                    if (basePtsUs < 0L) basePtsUs = ptsUs
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = (ptsUs - basePtsUs).coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(outTrack, buffer, info)
                }
                extractor.advance()
            }
            return basePtsUs >= 0L
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private suspend fun encodeMonoWavToAacM4a(
        inputFile: File,
        tmpM4a: File,
        startMs: Long,
        endMs: Long,
        bitrateBps: Int,
        targetSampleRate: Int
    ) {
        val tempWav = File(tmpM4a.parentFile, ".aac_src_${System.nanoTime()}.wav")
        try {
            if (inputFile.extension.equals("wav", ignoreCase = true)) {
                if (startMs > 0L || endMs < Long.MAX_VALUE) {
                    AudioPcmDsp.sliceWavFileMono(inputFile, startMs, endMs, tempWav)
                } else {
                    inputFile.copyTo(tempWav, overwrite = true)
                }
            } else {
                decodeAudioToMonoWavRaw(inputFile, tempWav, targetSampleRate, startMs, endMs, attenuateVocals = false, allowEmptySilenceFallback = true)
            }
            val hdr = AudioPcmDsp.readWavHeader(tempWav) ?: error("Invalid source WAV for AAC encode")
            val sr = hdr.sampleRate.coerceAtLeast(8_000)
            val ch = hdr.channels.coerceAtLeast(1)

            val encFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps.coerceIn(24_000, 128_000))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32_768)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val muxer = MediaMuxer(tmpM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerStarted = false
            var outTrack = -1

            try {
                encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()

                java.io.RandomAccessFile(tempWav, "r").use { raf ->
                    raf.seek(hdr.dataOffset)
                    var remaining = hdr.dataBytes
                    val readBuf = ByteArray(4096)
                    val info = MediaCodec.BufferInfo()
                    var inputDone = false
                    var outputDone = false
                    var totalFramesFed = 0L
                    var stallCount = 0
                    var iter = 0
                    val bytesPerFrame = 2L * ch

                    while (!outputDone) {
                        if ((iter++ and 31) == 0) {
                            currentCoroutineContext().ensureActive()
                            TaskPauseController.awaitIfPaused()
                        }
                        var progressed = false
                        if (!inputDone) {
                            val inIdx = encoder.dequeueInputBuffer(10_000L)
                            if (inIdx >= 0) {
                                progressed = true
                                val inBuf = encoder.getInputBuffer(inIdx)!!
                                inBuf.clear()
                                val toRead = minOf(readBuf.size.toLong(), inBuf.capacity().toLong(), remaining).toInt()
                                val read = if (toRead > 0) raf.read(readBuf, 0, toRead) else -1
                                if (read <= 0) {
                                    encoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    inBuf.put(readBuf, 0, read)
                                    val ptsUs = (totalFramesFed * 1_000_000L) / sr
                                    totalFramesFed += (read / bytesPerFrame)
                                    remaining -= read
                                    encoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                }
                            }
                        }

                        val outIdx = encoder.dequeueOutputBuffer(info, 10_000L)
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            progressed = true
                            if (!muxerStarted) {
                                outTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        } else if (outIdx >= 0) {
                            progressed = true
                            val outBuf = encoder.getOutputBuffer(outIdx)!!
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && muxerStarted) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer.writeSampleData(outTrack, outBuf, info)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }

                        if (progressed) stallCount = 0
                        else if (++stallCount >= MAX_STALL_ITERATIONS) outputDone = true
                    }
                }
            } finally {
                runCatching { encoder.stop(); encoder.release() }
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        } finally {
            runCatching { tempWav.delete() }
        }
    }
}
