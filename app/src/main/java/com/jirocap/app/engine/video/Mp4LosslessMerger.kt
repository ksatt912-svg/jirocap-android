package com.jirocap.app.engine.video

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.util.DiagnosticsLogger
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.max

internal data class ChunkBoundaryOffsets(
    val nextVideoOffsetUs: Long,
    val nextAudioOffsetUs: Long
)

internal data class ChunkTrackSignature(
    val width: Int,
    val height: Int,
    val orientationDegrees: Int,
    val sampleRate: Int,
    val channelCount: Int
)

/**
 * Lossless MP4 chunk concatenator using MediaExtractor + MediaMuxer
 * for long 2-hour movie segmented exports with zero re-encoding.
 * Features synchronized A/V chunk boundary anchoring (zero cumulative drift),
 * cross-chunk track/orientation compatibility validation, dynamic ByteBuffer sizing,
 * and atomic `.merge_tmp.mp4` -> final rename writes.
 */
object Mp4LosslessMerger {
    private const val DEFAULT_BUFFER_BYTES = 1024 * 1024
    private const val MAX_BUFFER_BYTES = 8 * 1024 * 1024

    /**
     * Synchronizes video and audio offsets at every chunk boundary so AAC frame granularity
     * (~21.33ms) vs video frame granularity (~33.33ms/41.67ms) never accumulates into
     * hundreds of milliseconds of A/V drift across 8-15 parts.
     */
    internal fun computeNextChunkOffsets(
        videoOffsetUs: Long,
        audioOffsetUs: Long,
        chunkVideoDurUs: Long,
        lastWrittenAudioEndUs: Long,
        audioFrameUs: Long
    ): ChunkBoundaryOffsets {
        val nextVideo = videoOffsetUs + chunkVideoDurUs.coerceAtLeast(0L)
        val clampedAudio = if (lastWrittenAudioEndUs > 0L) {
            // Keep next audio start monotonic (>= lastWrittenAudioEndUs) while anchored to nextVideo
            max(nextVideo, lastWrittenAudioEndUs).coerceAtMost(nextVideo + audioFrameUs.coerceAtLeast(10_000L))
        } else {
            nextVideo
        }
        return ChunkBoundaryOffsets(
            nextVideoOffsetUs = nextVideo,
            nextAudioOffsetUs = max(clampedAudio, audioOffsetUs)
        )
    }

    internal fun validateTrackCompatibility(
        ref: ChunkTrackSignature,
        incoming: ChunkTrackSignature,
        chunkIndex: Int
    ) {
        val issues = mutableListOf<String>()
        if (ref.width > 0 && incoming.width > 0 && (ref.width != incoming.width || ref.height != incoming.height)) {
            issues += "video ${incoming.width}x${incoming.height} != ${ref.width}x${ref.height}"
        }
        if (ref.orientationDegrees != incoming.orientationDegrees) {
            issues += "rotation ${incoming.orientationDegrees}° != ${ref.orientationDegrees}°"
        }
        if (ref.sampleRate > 0 && incoming.sampleRate > 0 && ref.sampleRate != incoming.sampleRate) {
            issues += "sampleRate ${incoming.sampleRate} != ${ref.sampleRate}"
        }
        if (ref.channelCount > 0 && incoming.channelCount > 0 && ref.channelCount != incoming.channelCount) {
            issues += "channels ${incoming.channelCount} != ${ref.channelCount}"
        }
        if (issues.isNotEmpty()) {
            throw IllegalStateException(
                "MP4 chunk ${chunkIndex + 1} track mismatch vs chunk 1 (${issues.joinToString(", ")}). " +
                    "Re-render mismatched part with uniform orientation/encoder settings."
            )
        }
    }

    fun mergeChunks(chunkFiles: List<File>, outputMp4: File): File {
        require(chunkFiles.isNotEmpty()) { "No MP4 chunks to merge" }
        if (chunkFiles.size == 1) {
            HttpClientProvider.writeToFileAtomically(outputMp4) { tmp ->
                chunkFiles.first().copyTo(tmp, overwrite = true)
            }
            return outputMp4
        }
        outputMp4.parentFile?.mkdirs()
        val tmpOut = File(outputMp4.parentFile, ".merge_tmp_${UUID.randomUUID().toString().take(8)}.mp4")
        val muxer = MediaMuxer(tmpOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var videoTrackOut = -1
        var audioTrackOut = -1
        var videoOffsetUs = 0L
        var audioOffsetUs = 0L
        var buffer = ByteBuffer.allocate(DEFAULT_BUFFER_BYTES)
        val info = MediaCodec.BufferInfo()
        var refSignature: ChunkTrackSignature? = null

        try {
            for ((idx, chunk) in chunkFiles.withIndex()) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(chunk.absolutePath)
                    var vIn = -1
                    var aIn = -1
                    var vDeclaredDurUs = 0L
                    var vDefaultFrameUs = 41_667L
                    var aDefaultFrameUs = 21_333L
                    var vWidth = 0
                    var vHeight = 0
                    var aSampleRate = 0
                    var aChannels = 0
                    var requiredBufSize = buffer.capacity()

                    var firstVideoFormat: MediaFormat? = null
                    for (t in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(t)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            val maxIn = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                            if (maxIn > requiredBufSize) {
                                requiredBufSize = maxIn.coerceAtMost(MAX_BUFFER_BYTES)
                            }
                        }
                        if (mime.startsWith("video/") && vIn < 0) {
                            vIn = t
                            firstVideoFormat = fmt
                            if (fmt.containsKey(MediaFormat.KEY_WIDTH)) vWidth = fmt.getInteger(MediaFormat.KEY_WIDTH)
                            if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) vHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT)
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
                            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                aSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                                aDefaultFrameUs = (1024L * 1_000_000L) / aSampleRate
                            }
                            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                aChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            }
                            if (idx == 0) audioTrackOut = muxer.addTrack(fmt)
                        }
                    }

                    if (requiredBufSize > buffer.capacity()) {
                        buffer = ByteBuffer.allocate(requiredBufSize)
                    }

                    val orientationHint = VideoOrientationUtils.extractRotationDegrees(chunk, firstVideoFormat)
                    val curSig = ChunkTrackSignature(vWidth, vHeight, orientationHint, aSampleRate, aChannels)
                    if (idx == 0) {
                        refSignature = curSig
                        muxer.setOrientationHint(orientationHint)
                        DiagnosticsLogger.info(
                            "Merge",
                            "Merging ${chunkFiles.size} MP4 chunks (${vWidth}x${vHeight}, rot=${orientationHint}°, sr=${aSampleRate}Hz)"
                        )
                        muxer.start()
                        muxerStarted = true
                    } else {
                        refSignature?.let { validateTrackCompatibility(it, curSig, idx) }
                    }

                    var maxV = 0L
                    var prevV = -1L
                    var lastVDelta = vDefaultFrameUs
                    if (vIn >= 0 && videoTrackOut >= 0) {
                        extractor.selectTrack(vIn)
                        while (true) {
                            buffer.clear()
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

                    val chunkVAdvance = max(vDeclaredDurUs, maxV + lastVDelta.coerceIn(10_000L, 100_000L))
                    val chunkVideoEndUs = videoOffsetUs + chunkVAdvance

                    var lastWrittenAudioEndUs = 0L
                    if (aIn >= 0 && audioTrackOut >= 0) {
                        extractor.selectTrack(aIn)
                        while (true) {
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            val outPts = audioOffsetUs + pts
                            // Drop trailing AAC boundary padding that exceeds chunkVideoEndUs + 1 AAC frame
                            if (idx < chunkFiles.lastIndex && outPts > chunkVideoEndUs + aDefaultFrameUs) {
                                break
                            }
                            info.offset = 0
                            info.size = size
                            info.presentationTimeUs = outPts
                            info.flags = extractor.sampleFlags
                            muxer.writeSampleData(audioTrackOut, buffer, info)
                            lastWrittenAudioEndUs = outPts + aDefaultFrameUs
                            extractor.advance()
                        }
                        extractor.unselectTrack(aIn)
                    }

                    val nextOffsets = computeNextChunkOffsets(
                        videoOffsetUs = videoOffsetUs,
                        audioOffsetUs = audioOffsetUs,
                        chunkVideoDurUs = chunkVAdvance,
                        lastWrittenAudioEndUs = lastWrittenAudioEndUs,
                        audioFrameUs = aDefaultFrameUs
                    )
                    videoOffsetUs = nextOffsets.nextVideoOffsetUs
                    audioOffsetUs = nextOffsets.nextAudioOffsetUs
                } finally {
                    runCatching { extractor.release() }
                }
            }
            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            runCatching { muxer.release() }
            check(tmpOut.exists() && tmpOut.length() > 0L) { "Merged MP4 output was empty" }
            HttpClientProvider.atomicMoveOrReplace(tmpOut, outputMp4)
        } catch (t: Throwable) {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { tmpOut.delete() }
            throw t
        }
        return outputMp4
    }
}
