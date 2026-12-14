package com.jirocap.app.engine.video

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Lossless MP4 chunk concatenator using MediaExtractor + MediaMuxer
 * for long 2-hour movie segmented exports with zero re-encoding.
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
                    for (t in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(t)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (mime.startsWith("video/") && vIn < 0) {
                            vIn = t
                            if (idx == 0) videoTrackOut = muxer.addTrack(fmt)
                        } else if (mime.startsWith("audio/") && aIn < 0) {
                            aIn = t
                            if (idx == 0) audioTrackOut = muxer.addTrack(fmt)
                        }
                    }
                    if (idx == 0) muxer.start()

                    var maxV = 0L
                    var maxA = 0L
                    if (vIn >= 0 && videoTrackOut >= 0) {
                        extractor.selectTrack(vIn)
                        while (true) {
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = extractor.sampleTime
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
                    if (aIn >= 0 && audioTrackOut >= 0) {
                        extractor.selectTrack(aIn)
                        while (true) {
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = extractor.sampleTime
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
                    videoOffsetUs += maxV + 41_667L // ~1 frame @ 24fps
                    audioOffsetUs += maxA + 23_220L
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
