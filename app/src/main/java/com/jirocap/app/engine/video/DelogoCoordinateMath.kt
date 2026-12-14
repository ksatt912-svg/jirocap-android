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
     */
    fun previewToSource(
        box: DelogoBox,
        crop: CropConfig,
        srcW: Int,
        srcH: Int,
        outW: Int,
        outH: Int
    ): DelogoBox {
        val safeBox = box.clamped()
        val p1 = mapPointPreviewToSource(safeBox.x, safeBox.y, crop, srcW, srcH, outW, outH)
        val p2 = mapPointPreviewToSource(safeBox.x + safeBox.w, safeBox.y + safeBox.h, crop, srcW, srcH, outW, outH)
        val x0 = min(p1.first, p2.first).coerceIn(0f, 0.98f)
        val x1 = max(p1.first, p2.first).coerceIn(x0 + 0.02f, 1f)
        val y0 = min(p1.second, p2.second).coerceIn(0f, 0.98f)
        val y1 = max(p1.second, p2.second).coerceIn(y0 + 0.02f, 1f)
        return safeBox.copy(
            x = x0,
            y = y0,
            w = (x1 - x0).coerceAtLeast(0.02f),
            h = (y1 - y0).coerceAtLeast(0.02f)
        ).clamped()
    }

    private fun mapPointPreviewToSource(
        uOut: Float,
        vOut: Float,
        crop: CropConfig,
        srcW: Int,
        srcH: Int,
        outW: Int,
        outH: Int
    ): Pair<Float, Float> {
        val cL = crop.cropLeft.coerceIn(0f, 0.45f)
        val cR = crop.cropRight.coerceIn(0.55f, 1f)
        val cT = crop.cropTop.coerceIn(0f, 0.45f)
        val cB = crop.cropBottom.coerceIn(0.55f, 1f)
        val croppedW = (srcW * (cR - cL)).coerceAtLeast(1f)
        val croppedH = (srcH * (cB - cT)).coerceAtLeast(1f)
        val srcAspect = croppedW / croppedH
        val outAspect = outW.coerceAtLeast(1).toFloat() / outH.coerceAtLeast(1).toFloat()

        // Step 1: Invert zoom + pan around canvas center
        val zoom = crop.zoom.coerceIn(0.5f, 4.0f)
        var u = (uOut - 0.5f - crop.panX) / zoom + 0.5f
        var v = (vOut - 0.5f - crop.panY) / zoom + 0.5f

        // Step 2: Invert horizontal mirror (video-only)
        if (crop.mirrorVideoOnly) {
            u = 1.0f - u
        }

        // Step 3: Invert aspect-ratio Fit/Fill projection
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
        val uCropped = ((u - 0.5f) * sx + 0.5f).coerceIn(0f, 1f)
        val vCropped = ((v - 0.5f) * sy + 0.5f).coerceIn(0f, 1f)

        // Step 4: Map from cropped window back to full raw source [0..1]
        val uSrc = (cL + uCropped * (cR - cL)).coerceIn(0f, 1f)
        val vSrc = (cT + vCropped * (cB - cT)).coerceIn(0f, 1f)
        return uSrc to vSrc
    }

    private fun makeEven(v: Int): Int = if (v % 2 == 0) v else v + 1
}
