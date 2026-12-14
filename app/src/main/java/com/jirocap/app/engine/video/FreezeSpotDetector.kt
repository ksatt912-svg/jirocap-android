package com.jirocap.app.engine.video

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Studio 99 freezedetect equivalent: scans downscaled ~320px frames to locate still/low-motion
 * timestamps so Auto Freeze-Zoom only triggers on calm spots instead of mid-action motion.
 */
object FreezeSpotDetector {
    suspend fun detectStillTimestampsMs(
        videoPath: String,
        durationMs: Long,
        sampleStepMs: Long = 1000L,
        maxSamples: Int = 180
    ): List<Long> = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        val spots = mutableListOf<Long>()
        try {
            retriever.setDataSource(videoPath)
            val step = (durationMs / maxSamples.coerceAtLeast(10)).coerceAtLeast(sampleStepMs)
            var prevLuma: IntArray? = null
            var tMs = 0L
            while (tMs < durationMs) {
                val raw = retriever.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (raw != null) {
                    val thumb = Bitmap.createScaledBitmap(raw, 64, 36, false)
                    if (thumb !== raw) raw.recycle()
                    val luma = IntArray(64 * 36)
                    for (y in 0 until 36) {
                        for (x in 0 until 64) {
                            val px = thumb.getPixel(x, y)
                            luma[y * 64 + x] = ((px shr 16 and 0xFF) * 3 + (px shr 8 and 0xFF) * 6 + (px and 0xFF)) / 10
                        }
                    }
                    thumb.recycle()
                    val prev = prevLuma
                    if (prev != null) {
                        var diffSum = 0L
                        for (i in luma.indices) diffSum += abs(luma[i] - prev[i])
                        val meanDiff = diffSum.toFloat() / luma.size
                        if (meanDiff < 7.5f) {
                            spots += tMs
                        }
                    }
                    prevLuma = luma
                }
                tMs += step
            }
        } catch (_: Throwable) {
            // Non-fatal: planner falls back cleanly to segment midpoints
        } finally {
            runCatching { retriever.release() }
        }
        spots
    }
}
