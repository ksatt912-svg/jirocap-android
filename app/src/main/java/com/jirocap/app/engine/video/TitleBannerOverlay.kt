package com.jirocap.app.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlaySettings
import com.jirocap.app.data.local.TitleOverlayConfig
import java.io.File
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM-safe math for clamping overlay anchor centers inside frame safe margins.
 */
object OverlayPositionMath {
    fun clampNormalizedCenter(
        posX: Float,
        posY: Float,
        boxW: Int,
        boxH: Int,
        frameW: Int,
        frameH: Int,
        safeMargin: Float
    ): Pair<Float, Float> {
        val halfW = (boxW.toFloat() / frameW.coerceAtLeast(1).toFloat()) * 0.5f
        val halfH = (boxH.toFloat() / frameH.coerceAtLeast(1).toFloat()) * 0.5f
        val minX = (safeMargin + halfW).coerceIn(0.02f, 0.50f)
        val maxX = (1f - safeMargin - halfW).coerceAtLeast(minX)
        val minY = (safeMargin + halfH).coerceIn(0.02f, 0.50f)
        val maxY = (1f - safeMargin - halfH).coerceAtLeast(minY)
        return posX.coerceIn(minX, maxX) to posY.coerceIn(minY, maxY)
    }
}

/**
 * Renders JiroCap Title + optional Episode Badge ({mm}, {n}, {total}) at final output resolution
 * with Myanmar font shaping, multi-line wrapping, custom .ttf/.otf support, and safe-edge clamping.
 */
@OptIn(UnstableApi::class)
class TitleBannerOverlay(
    private val context: Context,
    private val config: TitleOverlayConfig,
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

        val safeCfg = config.sanitized()
        val mainText = safeCfg.text.trim()
        val epTag = if (safeCfg.showEpisodeTag) safeCfg.formatEpisodeTag().trim() else ""
        if (!safeCfg.enabled || (mainText.isEmpty() && epTag.isEmpty())) {
            bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            return
        }

        val tf = resolveTypeface(context, safeCfg.fontName, safeCfg.customFontPath)
        val baseScale = min(vw, vh).toFloat() / 720f
        val maxContentW = ((vw * safeCfg.maxWidthFraction) - 36f * baseScale)
            .roundToInt()
            .coerceIn(120, (vw * 0.90f).roundToInt())

        var textPx = (safeCfg.fontSizeSp * 1.42f * baseScale).coerceIn(16f * baseScale, 76f * baseScale)
        val minAutoFitPx = (textPx * 0.72f).coerceAtLeast(14f * baseScale)

        val combinedText = when {
            epTag.isNotEmpty() && mainText.isNotEmpty() -> "$epTag · $mainText"
            mainText.isNotEmpty() -> mainText
            else -> epTag
        }

        val layoutAlign = when (safeCfg.textAlign) {
            "left" -> Layout.Alignment.ALIGN_NORMAL
            "right" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }

        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textPx
            color = safeCfg.textColorHex.toInt()
        }

        var probeLayout = buildLayout(combinedText, fillPaint, maxContentW, textPx, layoutAlign)
        if (safeCfg.autoFit) {
            while (probeLayout.lineCount > 3 && textPx > minAutoFitPx) {
                textPx = (textPx * 0.92f).coerceAtLeast(minAutoFitPx)
                fillPaint.textSize = textPx
                probeLayout = buildLayout(combinedText, fillPaint, maxContentW, textPx, layoutAlign)
            }
        }

        val strokeColor = safeCfg.strokeColorHex.toInt()
        val hasOutline = Color.alpha(strokeColor) > 0
        val strokeW = if (hasOutline) (textPx * 0.11f).coerceIn(2f, 7f) else 0f

        val actualMaxLineW = (0 until probeLayout.lineCount)
            .maxOfOrNull { probeLayout.getLineWidth(it) }
            ?: maxContentW.toFloat()
        val contentW = ceil(actualMaxLineW + strokeW * 2f + 4f).toInt().coerceIn(48, maxContentW)

        fillPaint.setShadowLayer(
            (textPx * 0.08f).coerceIn(1.2f, 4.5f),
            0f,
            (textPx * 0.05f).coerceIn(1f, 3f),
            Color.argb(170, 0, 0, 0)
        )

        val fillLayout = buildLayout(combinedText, fillPaint, contentW, textPx, layoutAlign)
        val strokeLayout = if (hasOutline) {
            val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = tf
                textSize = textPx
                color = strokeColor
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            buildLayout(combinedText, strokePaint, contentW, textPx, layoutAlign)
        } else null

        val padH = (textPx * 0.56f).roundToInt().coerceAtLeast(12)
        val padV = (textPx * 0.34f).roundToInt().coerceAtLeast(8)
        val boxW = (contentW + padH * 2).coerceIn(64, vw)
        val boxH = (fillLayout.height + padV * 2).coerceIn(36, vh)

        val bmp = Bitmap.createBitmap(boxW, boxH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (safeCfg.bgOpacity > 0.02f) {
            val baseBg = safeCfg.bgColorHex.toInt()
            val alpha = (safeCfg.bgOpacity.coerceIn(0f, 1f) * 255f).roundToInt()
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(alpha, Color.red(baseBg), Color.green(baseBg), Color.blue(baseBg))
            }
            val radius = (textPx * 0.38f).coerceIn(8f, 20f)
            val rect = RectF(1f, 1f, boxW - 1f, boxH - 1f)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (1.5f * baseScale).coerceIn(1.2f, 3.0f)
                color = Color.argb((alpha * 0.45f).roundToInt(), 255, 216, 77)
            }
            canvas.drawRoundRect(rect, radius, radius, borderPaint)
        }

        val dx = ((boxW - contentW) * 0.5f).coerceAtLeast(0f)
        canvas.save()
        canvas.translate(dx, padV.toFloat())
        strokeLayout?.draw(canvas)
        fillLayout.draw(canvas)
        canvas.restore()

        val (clampedX, clampedY) = OverlayPositionMath.clampNormalizedCenter(
            posX = safeCfg.posX,
            posY = safeCfg.posY,
            boxW = boxW,
            boxH = boxH,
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
        bitmap = bmp
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap
    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

    private fun buildLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        textPx: Float,
        alignment: Layout.Alignment
    ): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(32))
        .setAlignment(alignment)
        .setIncludePad(true)
        .setLineSpacing((textPx * 0.14f).coerceAtLeast(2f), 1.0f)
        .build()

    companion object {
        fun resolveTypeface(context: Context, assetFontName: String, customFontPath: String?): Typeface {
            if (!customFontPath.isNullOrBlank()) {
                val f = File(customFontPath)
                if (f.exists() && f.length() > 100L) {
                    runCatching { return Typeface.createFromFile(f) }
                }
            }
            return runCatching {
                Typeface.createFromAsset(context.assets, "fonts/$assetFontName")
            }.getOrElse {
                runCatching { Typeface.createFromAsset(context.assets, "fonts/Padauk-Bold.ttf") }
                    .getOrDefault(Typeface.DEFAULT_BOLD)
            }
        }
    }
}
