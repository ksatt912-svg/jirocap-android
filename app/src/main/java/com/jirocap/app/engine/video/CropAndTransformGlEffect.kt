package com.jirocap.app.engine.video

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.jirocap.app.data.local.CropConfig
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.ScaleFitMode

/**
 * Hardware GPU Ratio Crop, Fit (Blur/Solid Canvas) vs Fill, Zoom/Pan,
 * Video-only Horizontal Mirror, and optional animated Auto Freeze-Zoom (1.00 -> 1.06).
 */
@OptIn(UnstableApi::class)
class CropAndTransformGlEffect(
    private val cropConfig: CropConfig,
    private val exportResolution: ExportResolution,
    private val freezeZoomStart: Float = 1.0f,
    private val freezeZoomEnd: Float = 1.0f,
    private val clipDurationUs: Long = 1_500_000L
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        CropAndTransformShaderProgram(useHdr, cropConfig, exportResolution, freezeZoomStart, freezeZoomEnd, clipDurationUs)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
private class CropAndTransformShaderProgram(
    useHdr: Boolean,
    private val crop: CropConfig,
    private val resolution: ExportResolution,
    private val freezeZoomStart: Float,
    private val freezeZoomEnd: Float,
    private val clipDurationUs: Long
) : BaseGlShaderProgram(useHdr, 1) {

    private val glProgram: GlProgram
    private var srcW = 1280
    private var srcH = 720
    private var outW = 1280
    private var outH = 720
    private var firstPtsUs: Long = Long.MIN_VALUE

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
        srcW = inputWidth.coerceAtLeast(16)
        srcH = inputHeight.coerceAtLeast(16)
        val (w, h) = DelogoCoordinateMath.resolveOutputSize(srcW, srcH, crop.aspectRatio, resolution)
        outW = w
        outH = h
        return Size(outW, outH)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        if (firstPtsUs == Long.MIN_VALUE) firstPtsUs = presentationTimeUs
        val progress = if (clipDurationUs > 0L) {
            ((presentationTimeUs - firstPtsUs).toFloat() / clipDurationUs.toFloat()).coerceIn(0f, 1f)
        } else 0f
        val animZoom = freezeZoomStart + (freezeZoomEnd - freezeZoomStart) * progress
        val totalZoom = (crop.zoom * animZoom).coerceIn(0.5f, 4.5f)

        val cL = crop.cropLeft.coerceIn(0f, 0.45f)
        val cR = crop.cropRight.coerceIn(0.55f, 1f)
        val cT = crop.cropTop.coerceIn(0f, 0.45f)
        val cB = crop.cropBottom.coerceIn(0.55f, 1f)
        val croppedW = (srcW * (cR - cL)).coerceAtLeast(1f)
        val croppedH = (srcH * (cB - cT)).coerceAtLeast(1f)
        val srcAspect = croppedW / croppedH
        val outAspect = outW.toFloat() / outH.toFloat()

        var sx = 1f
        var sy = 1f
        when (crop.scaleMode) {
            ScaleFitMode.FILL_CROP -> {
                if (srcAspect > outAspect) sx = outAspect / srcAspect else sy = srcAspect / outAspect
            }
            ScaleFitMode.FIT_BLUR, ScaleFitMode.FIT_SOLID -> {
                if (srcAspect > outAspect) sy = srcAspect / outAspect else sx = outAspect / srcAspect
            }
        }
        val bgMode = when (crop.scaleMode) {
            ScaleFitMode.FILL_CROP -> 0
            ScaleFitMode.FIT_BLUR -> 1
            ScaleFitMode.FIT_SOLID -> 2
        }
        val r = ((crop.bgColorHex shr 16) and 0xFF) / 255f
        val g = ((crop.bgColorHex shr 8) and 0xFF) / 255f
        val b = (crop.bgColorHex and 0xFF) / 255f

        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform("uCropRect", floatArrayOf(cL, 1f - cB, cR, 1f - cT))
            glProgram.setFloatsUniform("uScalePan", floatArrayOf(sx, sy, crop.panX, -crop.panY))
            glProgram.setFloatsUniform("uZoomMirror", floatArrayOf(totalZoom, if (crop.mirrorVideoOnly) 1f else 0f, bgMode.toFloat(), 0f))
            glProgram.setFloatsUniform("uBgColor", floatArrayOf(r, g, b, 1f))
            glProgram.setFloatsUniform("uOutRes", floatArrayOf(outW.toFloat(), outH.toFloat()))
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun release() {
        super.release()
        try {
            glProgram.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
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
            uniform vec4 uCropRect;    // cL, cB_gl, cR, cT_gl
            uniform vec4 uScalePan;    // sx, sy, panX, panY_gl
            uniform vec4 uZoomMirror;  // zoom, mirror(0/1), bgMode(0=fill,1=blur,2=solid), unused
            uniform vec4 uBgColor;
            uniform vec2 uOutRes;
            varying vec2 vTexCoord;

            vec3 blurBackdrop(vec2 uv) {
                vec2 stepUv = 14.0 / max(uOutRes, vec2(1.0));
                vec3 sum = texture2D(uTexSampler, clamp(uv, 0.002, 0.998)).rgb * 0.24;
                sum += texture2D(uTexSampler, clamp(uv + vec2( stepUv.x, 0.0), 0.002, 0.998)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-stepUv.x, 0.0), 0.002, 0.998)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0,  stepUv.y), 0.002, 0.998)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, -stepUv.y), 0.002, 0.998)).rgb * 0.12;
                sum += texture2D(uTexSampler, clamp(uv + vec2( stepUv.x,  stepUv.y), 0.002, 0.998)).rgb * 0.07;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-stepUv.x,  stepUv.y), 0.002, 0.998)).rgb * 0.07;
                sum += texture2D(uTexSampler, clamp(uv + vec2( stepUv.x, -stepUv.y), 0.002, 0.998)).rgb * 0.07;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-stepUv.x, -stepUv.y), 0.002, 0.998)).rgb * 0.07;
                return sum * 0.65;
            }

            void main() {
                float zoom = uZoomMirror.x;
                float mirror = uZoomMirror.y;
                float bgMode = uZoomMirror.z;

                vec2 uv = (vTexCoord - 0.5 - uScalePan.zw) / zoom + 0.5;
                if (mirror > 0.5) uv.x = 1.0 - uv.x;

                vec2 mapped = (uv - 0.5) * uScalePan.xy + 0.5;
                if (mapped.x >= 0.0 && mapped.x <= 1.0 && mapped.y >= 0.0 && mapped.y <= 1.0) {
                    vec2 srcUv = vec2(
                        mix(uCropRect.x, uCropRect.z, mapped.x),
                        mix(uCropRect.y, uCropRect.w, mapped.y)
                    );
                    gl_FragColor = texture2D(uTexSampler, clamp(srcUv, 0.001, 0.999));
                } else if (bgMode > 0.5 && bgMode < 1.5) {
                    vec2 bgUv = (vTexCoord - 0.5) * 0.85 + 0.5;
                    if (mirror > 0.5) bgUv.x = 1.0 - bgUv.x;
                    gl_FragColor = vec4(blurBackdrop(bgUv), 1.0);
                } else {
                    gl_FragColor = uBgColor;
                }
            }
        """
    }
}
