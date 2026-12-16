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
import android.text.TextUtils
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlaySettings
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.local.RenderConfigEntity
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

data class TimedSubtitleCue(
    val startUs: Long,
    val endUs: Long,
    val text: String
)

/**
 * Myanmar-safe burned subtitle overlay rendered crisp at final output resolution (never mirrored).
 * Features:
 * - Aspect-aware responsive typography (16:9 landscape, 9:16 portrait, 1:1, 4:5) scaled from min(W, H)
 * - Automatic <= 2-line TTS-synchronized cue splitting via [SubtitleCueSplitter]
 * - Tight-fit rounded cinema pill box + crisp round outline + subtle drop shadow
 * - Dynamic bottom/top safe-margin clamping so subtitles never clip off-screen or into borders
 */
@OptIn(UnstableApi::class)
class SubtitleBurnOverlay(
    private val context: Context,
    private val cues: List<TimedSubtitleCue>,
    private val config: RenderConfigEntity
) : BitmapOverlay() {
    private var frameW = 1280
    private var frameH = 720
    private var expandedCues: List<TimedSubtitleCue> = cues
    private var lastCueIdx = -2
    private val emptyBmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    private var currentBmp: Bitmap = emptyBmp
    private var currentSettings: OverlaySettings = OverlaySettings.Builder().build()

    override fun configure(videoSize: Size) {
        frameW = videoSize.width.coerceAtLeast(128)
        frameH = videoSize.height.coerceAtLeast(128)
        expandedCues = SubtitleCueSplitter.splitAllCues(
            cues = cues,
            frameW = frameW,
            frameH = frameH,
            fontSizeSp = config.subtitleFontSizeSp
        )
        lastCueIdx = -2
        currentBmp = emptyBmp
        currentSettings = buildSafeSettings(emptyBmp.height)
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        ensureCue(presentationTimeUs)
        return currentBmp
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        ensureCue(presentationTimeUs)
        return currentSettings
    }

    private fun ensureCue(presentationTimeUs: Long) {
        if (!config.subtitleEnabled || expandedCues.isEmpty()) {
            if (lastCueIdx != -1) {
                lastCueIdx = -1
                currentBmp = emptyBmp
                currentSettings = buildSafeSettings(emptyBmp.height)
            }
            return
        }

        val idx = findActiveCueIndex(presentationTimeUs)
        if (idx == lastCueIdx) return
        lastCueIdx = idx
        if (idx < 0) {
            currentBmp = emptyBmp
            currentSettings = buildSafeSettings(emptyBmp.height)
            return
        }

        val text = expandedCues[idx].text.trim()
        if (text.isEmpty()) {
            currentBmp = emptyBmp
            currentSettings = buildSafeSettings(emptyBmp.height)
            return
        }

        val bmp = renderSubtitleBitmap(text)
        currentBmp = bmp
        currentSettings = buildSafeSettings(bmp.height)
    }

    private fun findActiveCueIndex(ptsUs: Long): Int {
        val lastIdx = expandedCues.lastIndex
        for (i in expandedCues.indices) {
            val c = expandedCues[i]
            val inside = if (i == lastIdx) {
                ptsUs in c.startUs..c.endUs
            } else {
                ptsUs >= c.startUs && ptsUs < c.endUs
            }
            if (inside) return i
        }
        return -1
    }

    private fun buildSafeSettings(bmpHeight: Int): OverlaySettings {
        val hasFrame = FrameStyleMode.fromId(config.frameStyleId) != FrameStyleMode.NONE
        val isLandscape = frameW >= frameH
        val safeMargin = when {
            hasFrame && isLandscape -> 0.075f
            hasFrame -> 0.055f
            isLandscape -> 0.045f
            else -> 0.040f
        }
        val halfHNorm = (bmpHeight.toFloat() / frameH.toFloat()).coerceIn(0f, 0.45f) * 0.5f
        val minCenterY = (safeMargin + halfHNorm).coerceIn(0.05f, 0.48f)
        val maxCenterY = (1f - safeMargin - halfHNorm).coerceAtLeast(minCenterY)
        val clampedCenterY = config.subtitlePosY.coerceIn(minCenterY, maxCenterY)
        val ndcY = 1f - (clampedCenterY * 2f)
        return OverlaySettings.Builder()
            .setBackgroundFrameAnchor(0f, ndcY)
            .setOverlayFrameAnchor(0f, 0f)
            .build()
    }

    private fun renderSubtitleBitmap(text: String): Bitmap {
        val tf = TitleBannerOverlay.resolveTypeface(context, config.subtitleFontName, config.subtitleCustomFontPath)
        val isLandscape = frameW >= frameH
        // Scale from the short edge so 1280x720 (16:9) and 720x1280 (9:16) share balanced visual proportions
        val baseScale = min(frameW, frameH).toFloat() / 720f
        val aspectMult = if (isLandscape) 1.54f else 1.46f
        val targetTextPx = (config.subtitleFontSizeSp * aspectMult * baseScale)
            .coerceIn(18f * baseScale, 66f * baseScale)
        val minAutoFitPx = (targetTextPx * 0.70f).coerceAtLeast(16f * baseScale)
        val maxTextWidth = (frameW * if (isLandscape) 0.80f else 0.84f).roundToInt().coerceAtLeast(120)

        var textPx = targetTextPx
        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textPx
            color = config.subtitleTextColorHex.toInt()
        }

        // Auto-fit font size slightly if wide Burmese glyphs wrap beyond 2 lines
        var probeLayout = buildLayout(text, fillPaint, maxTextWidth, textPx, capTwoLines = false)
        while (probeLayout.lineCount > 2 && textPx > minAutoFitPx) {
            textPx = (textPx * 0.92f).coerceAtLeast(minAutoFitPx)
            fillPaint.textSize = textPx
            probeLayout = buildLayout(text, fillPaint, maxTextWidth, textPx, capTwoLines = false)
        }
        if (probeLayout.lineCount > 2) {
            probeLayout = buildLayout(text, fillPaint, maxTextWidth, textPx, capTwoLines = true)
        }

        val outlineColor = config.subtitleOutlineColorHex.toInt()
        val hasOutline = Color.alpha(outlineColor) > 0
        val strokeW = if (hasOutline) (textPx * 0.16f).coerceIn(3.5f, 10.5f) else 0f

        // Hug actual text line width tightly instead of drawing a full-screen slab
        val actualMaxLineW = (0 until probeLayout.lineCount)
            .maxOfOrNull { probeLayout.getLineWidth(it) }
            ?: maxTextWidth.toFloat()
        val contentW = ceil(actualMaxLineW + strokeW * 2f + 4f).toInt().coerceIn(48, maxTextWidth)

        // Subtle drop shadow so subtitles stay legible even when Background Box is disabled
        fillPaint.setShadowLayer(
            (textPx * 0.08f).coerceIn(1.5f, 5f),
            0f,
            (textPx * 0.05f).coerceIn(1f, 3.5f),
            Color.argb(175, 0, 0, 0)
        )

        val fillLayout = buildLayout(text, fillPaint, contentW, textPx, capTwoLines = true)
        val strokeLayout = if (hasOutline) {
            val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = tf
                textSize = textPx
                color = outlineColor
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            buildLayout(text, strokePaint, contentW, textPx, capTwoLines = true)
        } else null

        val padH = (textPx * 0.62f).roundToInt().coerceAtLeast(14)
        val padV = (textPx * 0.34f).roundToInt().coerceAtLeast(10)
        val bmpW = (contentW + padH * 2).coerceAtMost(frameW)
        val bmpH = (fillLayout.height + padV * 2).coerceAtLeast(36)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (config.subtitleBoxEnabled && config.subtitleBoxOpacity > 0.02f) {
            val baseBg = config.subtitleBoxColorHex.toInt()
            val alpha = (config.subtitleBoxOpacity.coerceIn(0f, 1f) * 255f).roundToInt()
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(alpha, Color.red(baseBg), Color.green(baseBg), Color.blue(baseBg))
            }
            val r = (textPx * 0.38f).coerceIn(8f, 22f)
            val rect = RectF(1f, 1f, bmpW - 1f, bmpH - 1f)
            canvas.drawRoundRect(rect, r, r, bgPaint)

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (1.2f * baseScale).coerceIn(1f, 2.5f)
                color = Color.argb((alpha * 0.22f).roundToInt(), 255, 255, 255)
            }
            canvas.drawRoundRect(rect, r, r, borderPaint)
        }

        val dx = ((bmpW - contentW) * 0.5f).coerceAtLeast(0f)
        canvas.save()
        canvas.translate(dx, padV.toFloat())
        strokeLayout?.draw(canvas)
        fillLayout.draw(canvas)
        canvas.restore()
        return bmp
    }

    private fun buildLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        textPx: Float,
        capTwoLines: Boolean
    ): StaticLayout {
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(32))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(true)
            .setLineSpacing((textPx * 0.14f).coerceAtLeast(3f), 1.0f)
        if (capTwoLines) {
            builder.setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END)
        }
        return builder.build()
    }
}
