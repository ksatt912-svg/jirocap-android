package com.jirocap.app.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlaySettings
import com.jirocap.app.data.local.TitleOverlayConfig
import java.io.File
import kotlin.math.roundToInt

/**
 * Renders JiroCap Title + optional Episode Badge ({mm}, {n}, {total}) at final output resolution
 * with Myanmar font shaping, custom .ttf/.otf support, and Studio 99 auto-fit width scaling.
 */
@OptIn(UnstableApi::class)
class TitleBannerOverlay(
    private val context: Context,
    private val config: TitleOverlayConfig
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

        val mainText = config.text.trim()
        val epTag = if (config.showEpisodeTag) config.formatEpisodeTag().trim() else ""
        if (!config.enabled || (mainText.isEmpty() && epTag.isEmpty())) {
            bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            return
        }

        val tf = resolveTypeface(context, config.fontName, config.customFontPath)
        val maxBoxWidth = vw * 0.90f
        val scaleFactor = vw / 720f
        var textPx = (config.fontSizeSp * 1.45f * scaleFactor).coerceIn(22f, 96f)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textPx
            color = config.textColorHex.toInt()
            textAlign = Paint.Align.CENTER
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textPx
            color = config.strokeColorHex.toInt()
            style = Paint.Style.STROKE
            strokeWidth = (textPx * 0.12f).coerceIn(3f, 10f)
            strokeJoin = Paint.Join.ROUND
            textAlign = Paint.Align.CENTER
        }

        val combinedLine = when {
            epTag.isNotEmpty() && mainText.isNotEmpty() -> "$epTag  ·  $mainText"
            mainText.isNotEmpty() -> mainText
            else -> epTag
        }

        if (config.autoFit) {
            while (textPaint.measureText(combinedLine) > maxBoxWidth - 48f && textPx > 18f) {
                textPx -= 2f
                textPaint.textSize = textPx
                strokePaint.textSize = textPx
                strokePaint.strokeWidth = (textPx * 0.12f).coerceIn(2.5f, 8f)
            }
        }

        val padH = (26f * scaleFactor).coerceAtLeast(16f)
        val padV = (14f * scaleFactor).coerceAtLeast(10f)
        val fm = textPaint.fontMetrics
        val textW = textPaint.measureText(combinedLine)
        val boxW = (textW + padH * 2f).coerceIn(80f, maxBoxWidth).roundToInt()
        val boxH = ((fm.descent - fm.ascent) + padV * 2f).coerceAtLeast(48f).roundToInt()

        val bmp = Bitmap.createBitmap(boxW, boxH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (config.bgOpacity > 0.02f) {
            val baseBg = config.bgColorHex.toInt()
            val alpha = (config.bgOpacity.coerceIn(0f, 1f) * 255f).roundToInt()
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(alpha, Color.red(baseBg), Color.green(baseBg), Color.blue(baseBg))
            }
            val radius = (18f * scaleFactor).coerceAtLeast(10f)
            canvas.drawRoundRect(RectF(0f, 0f, boxW.toFloat(), boxH.toFloat()), radius, radius, bgPaint)
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
                color = Color.argb((alpha * 0.8f).roundToInt(), 56, 189, 248)
            }
            canvas.drawRoundRect(RectF(1.5f, 1.5f, boxW - 1.5f, boxH - 1.5f), radius, radius, borderPaint)
        }

        val cx = boxW / 2f
        val baseline = padV - fm.ascent
        canvas.drawText(combinedLine, cx, baseline, strokePaint)
        canvas.drawText(combinedLine, cx, baseline, textPaint)

        // Map normalized UI [0..1]x[0..1] (top-left origin) to Media3 NDC [-1..1]x[-1..1] (center origin, Y up)
        val ndcX = (config.posX.coerceIn(0.08f, 0.92f) * 2f) - 1f
        val ndcY = 1f - (config.posY.coerceIn(0.05f, 0.92f) * 2f)
        settings = OverlaySettings.Builder()
            .setBackgroundFrameAnchor(ndcX, ndcY)
            .setOverlayFrameAnchor(0f, 0f)
            .build()
        bitmap = bmp
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap
    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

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
