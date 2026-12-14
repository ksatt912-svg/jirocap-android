package com.jirocap.app.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.OverlaySettings
import com.jirocap.app.data.local.FrameStyleMode

/**
 * GPU Glass Border Shader for GLASS_LIVING / GLASS_FROSTED / GLASS_DARK styles.
 */
@OptIn(UnstableApi::class)
class GlassFrameGlEffect(
    private val style: FrameStyleMode,
    private val insetFraction: Float = 0.048f,
    private val cornerRadiusFraction: Float = 0.028f
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        GlassFrameShaderProgram(useHdr, style, insetFraction, cornerRadiusFraction)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = !style.isGlassShader
}

@OptIn(UnstableApi::class)
private class GlassFrameShaderProgram(
    useHdr: Boolean,
    private val style: FrameStyleMode,
    private val insetFrac: Float,
    private val cornerFrac: Float
) : BaseGlShaderProgram(useHdr, 1) {

    private val glProgram: GlProgram
    private var w = 1280
    private var h = 720

    init {
        try {
            glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            glProgram.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        w = inputWidth.coerceAtLeast(16)
        h = inputHeight.coerceAtLeast(16)
        return Size(w, h)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val frost = when (style) {
            FrameStyleMode.GLASS_FROSTED -> 0.14f
            FrameStyleMode.GLASS_DARK -> 0.03f
            else -> 0.06f
        }
        val dark = when (style) {
            FrameStyleMode.GLASS_DARK -> 0.36f
            FrameStyleMode.GLASS_FROSTED -> 0.06f
            else -> 0.10f
        }
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform("uRes", floatArrayOf(w.toFloat(), h.toFloat()))
            glProgram.setFloatsUniform("uParams", floatArrayOf(insetFrac, cornerFrac, frost, dark))
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun release() {
        super.release()
        try { glProgram.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexCoord = aFramePosition.xy * 0.5 + 0.5;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform vec2 uRes;
            uniform vec4 uParams; // inset, radius, frost, dark
            varying vec2 vTexCoord;

            float sdRoundedBox(vec2 p, vec2 b, float r) {
                vec2 q = abs(p) - b + vec2(r);
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            void main() {
                float minSide = min(uRes.x, uRes.y);
                float insetPx = minSide * uParams.x;
                float radiusPx = minSide * uParams.y;
                vec2 pxCoord = vTexCoord * uRes;
                vec2 halfSize = uRes * 0.5 - vec2(insetPx);
                float d = sdRoundedBox(pxCoord - uRes * 0.5, halfSize, radiusPx);

                if (d <= 0.0) {
                    vec3 inner = texture2D(uTexSampler, vTexCoord).rgb;
                    float rim = smoothstep(-2.5, 0.0, d);
                    gl_FragColor = vec4(mix(inner, vec3(0.82, 0.92, 1.0), rim * 0.35), 1.0);
                } else {
                    vec2 stepUv = 12.0 / max(uRes, vec2(1.0));
                    vec2 bgUv = (vTexCoord - 0.5) / 1.25 + 0.5;
                    vec3 blur = texture2D(uTexSampler, clamp(bgUv, 0.002, 0.998)).rgb * 0.28;
                    blur += texture2D(uTexSampler, clamp(bgUv + vec2( stepUv.x, 0.0), 0.002, 0.998)).rgb * 0.18;
                    blur += texture2D(uTexSampler, clamp(bgUv + vec2(-stepUv.x, 0.0), 0.002, 0.998)).rgb * 0.18;
                    blur += texture2D(uTexSampler, clamp(bgUv + vec2(0.0,  stepUv.y), 0.002, 0.998)).rgb * 0.18;
                    blur += texture2D(uTexSampler, clamp(bgUv + vec2(0.0, -stepUv.y), 0.002, 0.998)).rgb * 0.18;
                    blur = mix(blur, vec3(0.88, 0.94, 1.0), uParams.z);
                    blur *= (1.0 - uParams.w);
                    gl_FragColor = vec4(blur, 1.0);
                }
            }
        """
    }
}

/**
 * Crisp Canvas-rendered Border/Frame overlay for Solid, Rounded, JiroCap Electric Blue,
 * Cinema Letterbox, Gold Accent, Crimson Thriller, and Emerald Studio frames.
 */
@OptIn(UnstableApi::class)
class StyledFrameOverlay(
    private val style: FrameStyleMode,
    private val thicknessPx: Int,
    private val customColorHex: Long,
    private val cornerRadiusPx: Int
) : BitmapOverlay() {
    private var curW = -1
    private var curH = -1
    private var bitmap: Bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    private val settings = OverlaySettings.Builder().build()

    override fun configure(videoSize: Size) {
        val vw = videoSize.width.coerceAtLeast(64)
        val vh = videoSize.height.coerceAtLeast(64)
        if (vw == curW && vh == curH) return
        curW = vw
        curH = vh
        val bmp = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val stroke = thicknessPx.coerceIn(4, 48).toFloat()
        val radius = cornerRadiusPx.coerceIn(0, 80).toFloat()
        val accent = if (style == FrameStyleMode.SOLID_BORDER || style == FrameStyleMode.ROUNDED_BORDER) {
            customColorHex.toInt()
        } else {
            style.accentHex.toInt()
        }

        when (style) {
            FrameStyleMode.CINEMA_CLEAN -> {
                val barH = (vh * 0.065f).coerceAtLeast(24f)
                val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 8, 12, 22) }
                canvas.drawRect(0f, 0f, vw.toFloat(), barH, barPaint)
                canvas.drawRect(0f, vh - barH, vw.toFloat(), vh.toFloat(), barPaint)
                val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = accent
                    strokeWidth = 3f
                }
                canvas.drawLine(0f, barH, vw.toFloat(), barH, linePaint)
                canvas.drawLine(0f, vh - barH, vw.toFloat(), vh - barH, linePaint)
            }
            FrameStyleMode.JIROCAP_ELECTRIC, FrameStyleMode.GOLD_STRIPE -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.style = Paint.Style.STROKE
                    strokeWidth = stroke
                    shader = LinearGradient(
                        0f, 0f, vw.toFloat(), vh.toFloat(),
                        intArrayOf(accent, Color.rgb(37, 99, 235), Color.rgb(245, 158, 11)),
                        null,
                        Shader.TileMode.CLAMP
                    )
                }
                val half = stroke / 2f
                canvas.drawRoundRect(RectF(half, half, vw - half, vh - half), radius, radius, p)
            }
            else -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.style = Paint.Style.STROKE
                    strokeWidth = stroke
                    color = accent
                }
                val half = stroke / 2f
                val r = if (style == FrameStyleMode.SOLID_BORDER) 0f else radius
                canvas.drawRoundRect(RectF(half, half, vw - half, vh - half), r, r, p)
            }
        }
        bitmap = bmp
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap
    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings
}
