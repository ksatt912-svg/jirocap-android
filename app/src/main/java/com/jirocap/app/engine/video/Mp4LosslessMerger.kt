package com.jirocap.app.engine.video

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.jirocap.app.util.DiagnosticsLogger
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Lossless MP4 chunk concatenator using MediaExtractor + MediaMuxer
 * for long 2-hour movie segmented exports with zero re-encoding.
 * Computes exact per-track frame/duration offsets instead of hardcoded fps constants.
 */
object Mp4LosslessMerger {
    fun mergeChunks(chunkFiles: List<File>, outputMp4: File): File {
        require(chunkFiles.isNotEmpty()) { "No MP4 chunks to merge" }
        if (chunkFiles.size == 1) {
            chunkFiles.first().copyTo(outputMp4, overwrite = true)
            return outputMp4
        }
        outputMp4.parentFile?.mkdirs()
        val muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrackOut = -1
        var audioTrackOut = -1
        var videoOffsetUs = 0L
        var audioOffsetUs = 0L
        val buffer = ByteBuffer.allocate(1024 * 1024)
        val info = MediaCodec.BufferInfo()

        try {
            for ((idx, chunk) in chunkFiles.withIndex()) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(chunk.absolutePath)
                    var vIn = -1
                    var aIn = -1
                    var vDeclaredDurUs = 0L
                    var aDeclaredDurUs = 0L
                    var vDefaultFrameUs = 41_667L
                    var aDefaultFrameUs = 21_333L

                    var firstVideoFormat: MediaFormat? = null
                    for (t in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(t)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (mime.startsWith("video/") && vIn < 0) {
                            vIn = t
                            firstVideoFormat = fmt
                            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                                vDeclaredDurUs = fmt.getLong(MediaFormat.KEY_DURATION)
                            }
                            if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                                val fps = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                                    .getOrElse { runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrDefault(24.0) }
                                if (fps > 1.0) vDefaultFrameUs = (1_000_000.0 / fps).toLong()
                            }
                            if (idx == 0) videoTrackOut = muxer.addTrack(fmt)
                        } else if (mime.startsWith("audio/") && aIn < 0) {
                            aIn = t
                            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                                aDeclaredDurUs = fmt.getLong(MediaFormat.KEY_DURATION)
                            }
                            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                                aDefaultFrameUs = (1024L * 1_000_000L) / sr
                            }
                            if (idx == 0) audioTrackOut = muxer.addTrack(fmt)
                        }
                    }
                    if (idx == 0) {
                        // Preserve MP4 container display orientation (0/90/180/270) — MediaMuxer.addTrack ignores KEY_ROTATION
                        val orientationHint = VideoOrientationUtils.extractRotationDegrees(chunk, firstVideoFormat)
                        muxer.setOrientationHint(orientationHint)
                        DiagnosticsLogger.info("Merge", "Merging ${chunkFiles.size} MP4 chunks (orientationHint=${orientationHint}°)")
                        muxer.start()
                    }

                    var maxV = 0L
                    var prevV = -1L
                    var lastVDelta = vDefaultFrameUs
                    if (vIn >= 0 && videoTrackOut >= 0) {
                        extractor.selectTrack(vIn)
                        while (true) {
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            if (prevV >= 0L && pts > prevV) {
                                lastVDelta = pts - prevV
                            }
                            prevV = pts
                            info.offset = 0
                            info.size = size
                            info.presentationTimeUs = videoOffsetUs + pts
                            info.flags = extractor.sampleFlags
                            muxer.writeSampleData(videoTrackOut, buffer, info)
                            if (pts > maxV) maxV = pts
                            extractor.advance()
                        }
                        extractor.unselectTrack(vIn)
                    }

                    var maxA = 0L
                    var prevA = -1L
                    var lastADelta = aDefaultFrameUs
                    if (aIn >= 0 && audioTrackOut >= 0) {
                        extractor.selectTrack(aIn)
                        while (true) {
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            if (prevA >= 0L && pts > prevA) {
                                lastADelta = pts - prevA
                            }
                            prevA = pts
                            info.offset = 0
                            info.size = size
                            info.presentationTimeUs = audioOffsetUs + pts
                            info.flags = extractor.sampleFlags
                            muxer.writeSampleData(audioTrackOut, buffer, info)
                            if (pts > maxA) maxA = pts
                            extractor.advance()
                        }
                        extractor.unselectTrack(aIn)
                    }

                    val chunkVAdvance = max(vDeclaredDurUs, maxV + lastVDelta.coerceIn(10_000L, 100_000L))
                    val chunkAAdvance = max(aDeclaredDurUs, maxA + lastADelta.coerceIn(10_000L, 100_000L))
                    videoOffsetUs += chunkVAdvance
                    audioOffsetUs += chunkAAdvance
                } finally {
                    runCatching { extractor.release() }
                }
            }
        } finally {
            runCatching { muxer.stop(); muxer.release() }
        }
        return outputMp4
    }
}
