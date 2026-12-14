package com.jirocap.app.engine.video

import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.CropConfig
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.ScaleFitMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure math mapping between WYSIWYG post-crop preview coordinates and raw source texture coordinates.
 * Guarantees DelogoGlEffect removes watermarks cleanly BEFORE Fit blurred backdrops, Mirror, or Freeze-Zoom run.
 */
object DelogoCoordinateMath {

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

    fun resolveOutputSize(
        srcW: Int,
        srcH: Int,
        aspectRatio: AspectRatioMode,
        resolution: ExportResolution
    ): Pair<Int, Int> {
        val safeW = srcW.coerceAtLeast(16)
        val safeH = srcH.coerceAtLeast(16)
        val longEdge = resolution.longEdgePx
        val (rw, rh) = if (aspectRatio == AspectRatioMode.ORIGINAL) {
            safeW to safeH
        } else {
            aspectRatio.ratioWidth to aspectRatio.ratioHeight
        }
        val (rawW, rawH) = if (rw >= rh) {
            longEdge to ((longEdge.toDouble() * rh) / rw).roundToInt()
        } else {
            ((longEdge.toDouble() * rw) / rh).roundToInt() to longEdge
        }
        return makeEven(rawW.coerceAtLeast(128)) to makeEven(rawH.coerceAtLeast(128))
    }

    /**
     * Inverse-maps a DelogoBox drawn on the WYSIWYG preview canvas [0..1]x[0..1]
     * back to raw source texture [0..1]x[0..1] coordinates.
     * Returns null if the box lies completely outside the visible video rect (e.g. in Fit letterbox bars).
     */
    fun previewToSource(
        box: DelogoBox,
        crop: CropConfig,
        srcW: Int,
        srcH: Int,
        outW: Int,
        outH: Int
    ): DelogoBox? {
        val sanitizedBox = box.copy(
            x = box.x.finiteOr(0.05f),
            y = box.y.finiteOr(0.80f),
            w = box.w.finiteOr(0.20f),
            h = box.h.finiteOr(0.10f),
            strength = box.strength.finiteOr(0.70f),
            feather = box.feather.finiteOr(0.12f)
        ).clamped()

        val cL = crop.cropLeft.finiteOr(0f).coerceIn(0f, 0.45f)
        val cR = crop.cropRight.finiteOr(1f).coerceIn(0.55f, 1f)
        val cT = crop.cropTop.finiteOr(0f).coerceIn(0f, 0.45f)
        val cB = crop.cropBottom.finiteOr(1f).coerceIn(0.55f, 1f)

        val p1 = mapPointPreviewToCroppedUnclamped(sanitizedBox.x, sanitizedBox.y, crop, cL, cR, cT, cB, srcW, srcH, outW, outH)
        val p2 = mapPointPreviewToCroppedUnclamped(sanitizedBox.x + sanitizedBox.w, sanitizedBox.y + sanitizedBox.h, crop, cL, cR, cT, cB, srcW, srcH, outW, outH)

        val rawMinX = min(p1.first, p2.first)
        val rawMaxX = max(p1.first, p2.first)
        val rawMinY = min(p1.second, p2.second)
        val rawMaxY = max(p1.second, p2.second)

        // Skip boxes drawn purely in FIT_BLUR / FIT_SOLID letterbox padding outside the video image
        if (rawMaxX <= 0f || rawMinX >= 1f || rawMaxY <= 0f || rawMinY >= 1f) {
            return null
        }

        val uCropped0 = rawMinX.coerceIn(0f, 1f)
        val uCropped1 = rawMaxX.coerceIn(0f, 1f)
        val vCropped0 = rawMinY.coerceIn(0f, 1f)
        val vCropped1 = rawMaxY.coerceIn(0f, 1f)

        val x0 = (cL + uCropped0 * (cR - cL)).coerceIn(0f, 0.97f)
        val x1 = (cL + uCropped1 * (cR - cL)).coerceIn(x0 + 0.02f, 1f)
        val y0 = (cT + vCropped0 * (cB - cT)).coerceIn(0f, 0.985f)
        val y1 = (cT + vCropped1 * (cB - cT)).coerceIn(y0 + 0.015f, 1f)

        return sanitizedBox.copy(
            x = x0,
            y = y0,
            w = (x1 - x0).coerceAtLeast(0.02f),
            h = (y1 - y0).coerceAtLeast(0.015f)
        ).clamped()
    }

    private fun mapPointPreviewToCroppedUnclamped(
        uOut: Float,
        vOut: Float,
        crop: CropConfig,
        cL: Float,
        cR: Float,
        cT: Float,
        cB: Float,
        srcW: Int,
        srcH: Int,
        outW: Int,
        outH: Int
    ): Pair<Float, Float> {
        val croppedW = (srcW.coerceAtLeast(1) * (cR - cL)).coerceAtLeast(1f)
        val croppedH = (srcH.coerceAtLeast(1) * (cB - cT)).coerceAtLeast(1f)
        val srcAspect = croppedW / croppedH
        val outAspect = outW.coerceAtLeast(1).toFloat() / outH.coerceAtLeast(1).toFloat()

        // Step 1: Invert zoom + pan around canvas center
        val zoom = crop.zoom.finiteOr(1.0f).coerceIn(0.5f, 4.0f)
        val panX = crop.panX.finiteOr(0f).coerceIn(-1.5f, 1.5f)
        val panY = crop.panY.finiteOr(0f).coerceIn(-1.5f, 1.5f)
        var u = (uOut - 0.5f - panX) / zoom + 0.5f
        var v = (vOut - 0.5f - panY) / zoom + 0.5f

        // Step 2: Invert horizontal mirror (video-only)
        if (crop.mirrorVideoOnly) {
            u = 1.0f - u
        }

        // Step 3: Invert aspect-ratio Fit/Fill projection (unclamped so letterbox intersection check is exact)
        var sx = 1.0f
        var sy = 1.0f
        when (crop.scaleMode) {
            ScaleFitMode.FILL_CROP -> {
                if (srcAspect > outAspect) {
                    sx = outAspect / srcAspect
                } else {
                    sy = srcAspect / outAspect
                }
            }
            ScaleFitMode.FIT_BLUR, ScaleFitMode.FIT_SOLID -> {
                if (srcAspect > outAspect) {
                    sy = srcAspect / outAspect
                } else {
                    sx = outAspect / srcAspect
                }
            }
        }
        val uCropped = (u - 0.5f) * sx + 0.5f
        val vCropped = (v - 0.5f) * sy + 0.5f
        return uCropped to vCropped
    }

    private fun makeEven(v: Int): Int = if (v % 2 == 0) v else v + 1
}
