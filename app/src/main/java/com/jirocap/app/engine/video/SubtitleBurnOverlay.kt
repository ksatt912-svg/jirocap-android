package com.jirocap.app.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlaySettings
import com.jirocap.app.data.local.RenderConfigEntity
import kotlin.math.roundToInt

data class TimedSubtitleCue(
    val startUs: Long,
    val endUs: Long,
    val text: String
)

/**
 * Myanmar-safe burned subtitle overlay rendered crisp at final output resolution (never mirrored).
 */
@OptIn(UnstableApi::class)
class SubtitleBurnOverlay(
    private val context: Context,
    private val cues: List<TimedSubtitleCue>,
    private val config: RenderConfigEntity
) : BitmapOverlay() {
    private var frameW = 1280
    private var frameH = 720
    private var lastCueIdx = -2
    private val emptyBmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    private var currentBmp: Bitmap = emptyBmp
    private var settings = OverlaySettings.Builder().build()

    override fun configure(videoSize: Size) {
        frameW = videoSize.width.coerceAtLeast(128)
        frameH = videoSize.height.coerceAtLeast(128)
        val ndcY = 1f - (config.subtitlePosY.coerceIn(0.10f, 0.94f) * 2f)
        settings = OverlaySettings.Builder()
            .setBackgroundFrameAnchor(0f, ndcY)
            .setOverlayFrameAnchor(0f, 0f)
            .build()
        lastCueIdx = -2
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        if (!config.subtitleEnabled || cues.isEmpty()) return emptyBmp
        val idx = cues.indexOfFirst { presentationTimeUs in it.startUs..it.endUs }
        if (idx == lastCueIdx) return currentBmp
        lastCueIdx = idx
        if (idx < 0) {
            currentBmp = emptyBmp
            return emptyBmp
        }
        val text = cues[idx].text.trim()
        if (text.isEmpty()) {
            currentBmp = emptyBmp
            return emptyBmp
        }
        currentBmp = renderSubtitleBitmap(text)
        return currentBmp
    }

    private fun renderSubtitleBitmap(text: String): Bitmap {
        val tf = TitleBannerOverlay.resolveTypeface(context, config.subtitleFontName, config.subtitleCustomFontPath)
        val scale = frameW / 720f
        val textPx = (config.subtitleFontSizeSp * 1.45f * scale).coerceIn(20f, 84f)
        val maxTextWidth = (frameW * 0.88f).roundToInt().coerceAtLeast(120)

        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textPx
            color = config.subtitleTextColorHex.toInt()
        }
        val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textPx
            color = config.subtitleOutlineColorHex.toInt()
            style = Paint.Style.STROKE
            strokeWidth = (textPx * 0.14f).coerceIn(3f, 9f)
            strokeJoin = Paint.Join.ROUND
        }

        val fillLayout = StaticLayout.Builder.obtain(text, 0, text.length, fillPaint, maxTextWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(6f * scale, 1.0f)
            .build()
        val strokeLayout = StaticLayout.Builder.obtain(text, 0, text.length, strokePaint, maxTextWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(6f * scale, 1.0f)
            .build()

        val padH = (22f * scale).roundToInt().coerceAtLeast(12)
        val padV = (12f * scale).roundToInt().coerceAtLeast(8)
        val bmpW = (maxTextWidth + padH * 2).coerceAtMost(frameW)
        val bmpH = (fillLayout.height + padV * 2).coerceAtLeast(40)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (config.subtitleBoxEnabled && config.subtitleBoxOpacity > 0.02f) {
            val baseBg = config.subtitleBoxColorHex.toInt()
            val alpha = (config.subtitleBoxOpacity.coerceIn(0f, 1f) * 255f).roundToInt()
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(alpha, Color.red(baseBg), Color.green(baseBg), Color.blue(baseBg))
            }
            val r = (14f * scale).coerceAtLeast(8f)
            canvas.drawRoundRect(RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat()), r, r, bgPaint)
        }

        canvas.save()
        canvas.translate(padH.toFloat(), padV.toFloat())
        strokeLayout.draw(canvas)
        fillLayout.draw(canvas)
        canvas.restore()
        return bmp
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings
}
