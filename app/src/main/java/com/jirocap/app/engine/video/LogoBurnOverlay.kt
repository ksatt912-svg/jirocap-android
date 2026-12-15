package com.jirocap.app.engine.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlaySettings
import com.jirocap.app.data.local.LogoOverlayConfig
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders the user's PNG/image channel Logo at final export resolution (never mirrored),
 * sized proportionally to `min(frameW, frameH)` and clamped cleanly inside safe frame bounds.
 */
@OptIn(UnstableApi::class)
class LogoBurnOverlay(
    private val config: LogoOverlayConfig,
    private val hasFrame: Boolean = false
) : BitmapOverlay() {
    private var curW = -1
    private var curH = -1
    private var bitmap: Bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    private var settings = OverlaySettings.Builder().build()

    override fun configure(videoSize: Size) {
        val vw = videoSize.width.coerceAtLeast(128)
        val vh = videoSize.height.coerceAtLeast(128)
        if (vw == curW && vh == curH) return
        curW = vw
        curH = vh

        val safeCfg = config.clamped()
        val path = safeCfg.imagePath
        val file = if (!path.isNullOrBlank()) File(path) else null
        if (!safeCfg.enabled || file == null || !file.exists() || file.length() < 64L) {
            bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            return
        }

        val decoded = decodeSampledBitmap(file.absolutePath, 1024)
        if (decoded == null || decoded.width <= 0 || decoded.height <= 0) {
            bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            return
        }

        val minDim = min(vw, vh).toFloat()
        val targetBasePx = (minDim * safeCfg.sizeFraction).coerceIn(32f, minDim * 0.40f)
        val srcAspect = decoded.width.toFloat() / decoded.height.toFloat()
        val (outW, outH) = if (srcAspect >= 1f) {
            val h = targetBasePx.roundToInt().coerceAtLeast(24)
            val w = (targetBasePx * srcAspect).roundToInt().coerceIn(24, (vw * 0.55f).roundToInt())
            w to h
        } else {
            val w = targetBasePx.roundToInt().coerceAtLeast(24)
            val h = (targetBasePx / srcAspect).roundToInt().coerceIn(24, (vh * 0.55f).roundToInt())
            w to h
        }

        val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = (safeCfg.opacity * 255f).roundToInt().coerceIn(25, 255)
        }
        canvas.drawBitmap(decoded, null, Rect(0, 0, outW, outH), paint)
        decoded.recycle()

        val (clampedX, clampedY) = OverlayPositionMath.clampNormalizedCenter(
            posX = safeCfg.posX,
            posY = safeCfg.posY,
            boxW = outW,
            boxH = outH,
            frameW = vw,
            frameH = vh,
            safeMargin = if (hasFrame) 0.055f else 0.025f
        )
        val ndcX = (clampedX * 2f) - 1f
        val ndcY = 1f - (clampedY * 2f)
        settings = OverlaySettings.Builder()
            .setBackgroundFrameAnchor(ndcX, ndcY)
            .setOverlayFrameAnchor(0f, 0f)
            .build()
        bitmap = outBmp
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap
    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

    companion object {
        fun decodeSampledBitmap(path: String, maxEdgePx: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val rawMax = maxOf(bounds.outWidth, bounds.outHeight)
            if (rawMax <= 0) return null
            var sample = 1
            while (rawMax / sample > maxEdgePx * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            return runCatching { BitmapFactory.decodeFile(path, opts) }.getOrNull()
        }
    }
}
