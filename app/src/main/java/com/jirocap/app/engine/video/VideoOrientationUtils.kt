package com.jirocap.app.engine.video

import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.ExportResolution
import java.io.File

data class VideoDisplayMeta(
    val rawWidth: Int,
    val rawHeight: Int,
    val rotationDegrees: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val durationMs: Long
)

/**
 * Pure orientation & display-dimension utilities guaranteeing both 9:16 portrait and 16:9 landscape
 * videos stay upright across import, preview, Delogo coordinate math, Media3 Transformer export,
 * and lossless MediaMuxer chunk/part merging.
 */
object VideoOrientationUtils {

    private const val ERROR_CODE_ENCODER_INIT_FAILED = 4001
    private const val ERROR_CODE_ENCODING_FAILED = 4002
    private const val ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED = 4003

    /**
     * Normalizes any rotation angle to one of the four valid MP4 / MediaMuxer orientation hints:
     * 0, 90, 180, or 270 degrees.
     */
    fun normalizeRotationDegrees(rawDegrees: Int): Int {
        val mod = ((rawDegrees % 360) + 360) % 360
        return when (((mod + 45) / 90) % 4) {
            1 -> 90
            2 -> 180
            3 -> 270
            else -> 0
        }
    }

    /**
     * Converts raw coded (width, height) + container rotation metadata into upright display dimensions.
     * Swaps width and height whenever rotation is 90 or 270 degrees.
     */
    fun resolveDisplayDimensions(rawWidth: Int, rawHeight: Int, rotationDegrees: Int): Pair<Int, Int> {
        val safeW = rawWidth.coerceAtLeast(16)
        val safeH = rawHeight.coerceAtLeast(16)
        val normRot = normalizeRotationDegrees(rotationDegrees)
        return if (normRot == 90 || normRot == 270) {
            safeH to safeW
        } else {
            safeW to safeH
        }
    }

    /**
     * Returns true when a portrait-encoding attempt failed with a hardware encoder compatibility
     * error and should safely fall back to landscape encoding + container orientation metadata.
     */
    fun isEncoderCompatibilityError(errorCode: Int): Boolean =
        errorCode == ERROR_CODE_ENCODER_INIT_FAILED ||
            errorCode == ERROR_CODE_ENCODING_FAILED ||
            errorCode == ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED

    /**
     * Returns true if the resolved export frame is portrait (height > width).
     */
    fun isPortraitOutput(
        displaySrcW: Int,
        displaySrcH: Int,
        aspectRatio: AspectRatioMode,
        resolution: ExportResolution
    ): Boolean {
        val (outW, outH) = DelogoCoordinateMath.resolveOutputSize(displaySrcW, displaySrcH, aspectRatio, resolution)
        return outH > outW
    }

    /**
     * Probes true upright display dimensions and rotation metadata from a local MP4 file.
     */
    fun probeDisplayMeta(
        videoPath: String,
        fallbackWidth: Int = 1280,
        fallbackHeight: Int = 720,
        fallbackDurationMs: Long = 0L
    ): VideoDisplayMeta {
        val file = File(videoPath)
        if (!file.exists()) {
            val safeW = fallbackWidth.coerceAtLeast(16)
            val safeH = fallbackHeight.coerceAtLeast(16)
            return VideoDisplayMeta(safeW, safeH, 0, safeW, safeH, fallbackDurationMs)
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoPath)
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: fallbackDurationMs
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                ?: fallbackWidth
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                ?: fallbackHeight
            val rot = normalizeRotationDegrees(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            )
            val (dispW, dispH) = resolveDisplayDimensions(rawW, rawH, rot)
            VideoDisplayMeta(
                rawWidth = rawW.coerceAtLeast(16),
                rawHeight = rawH.coerceAtLeast(16),
                rotationDegrees = rot,
                displayWidth = dispW,
                displayHeight = dispH,
                durationMs = dur
            )
        } catch (_: Throwable) {
            val safeW = fallbackWidth.coerceAtLeast(16)
            val safeH = fallbackHeight.coerceAtLeast(16)
            VideoDisplayMeta(safeW, safeH, 0, safeW, safeH, fallbackDurationMs)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Extracts normalized MP4 video rotation (0/90/180/270) from a MediaFormat track,
     * falling back to MediaMetadataRetriever when the extractor omits MediaFormat.KEY_ROTATION.
     */
    fun extractRotationDegrees(file: File, videoFormat: MediaFormat?): Int {
        if (videoFormat != null && videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            val fromFmt = runCatching { videoFormat.getInteger(MediaFormat.KEY_ROTATION) }.getOrNull()
            if (fromFmt != null) return normalizeRotationDegrees(fromFmt)
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            normalizeRotationDegrees(raw)
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }
}
