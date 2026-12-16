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
import com.jirocap.app.data.local.AntiHashFilterMode

/**
 * Lightweight GPU video filter that gently alters pixel/DCT structure
 * (subtle overscan scale + sub-pixel UV shift + micro contrast/saturation/channel curve +
 * low-amplitude spatiotemporal LSB grain) so exported frames diverge cleanly from source pixel
 * hashes without visibly degrading image quality or blurring overlaid text.
 */
@OptIn(UnstableApi::class)
class AntiHashFilterGlEffect(
    private val mode: AntiHashFilterMode
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        AntiHashFilterShaderProgram(useHdr, mode)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = mode == AntiHashFilterMode.OFF
}

@OptIn(UnstableApi::class)
private class AntiHashFilterShaderProgram(
    useHdr: Boolean,
    private val mode: AntiHashFilterMode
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
        val phase = ((presentationTimeUs / 1_000L) % 10_000L).toFloat() * 0.031f
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform(
                "uTone",
                floatArrayOf(mode.microScale, mode.contrast, mode.saturation, mode.brightness)
            )
            glProgram.setFloatsUniform(
                "uShift",
                floatArrayOf(mode.redShift, mode.greenShift, mode.blueShift, mode.curveMix)
            )
            glProgram.setFloatsUniform(
                "uGrainPhase",
                floatArrayOf(mode.grain, phase, w.toFloat(), h.toFloat())
            )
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
            uniform vec4 uTone;       // microScale, contrast, saturation, brightness
            uniform vec4 uShift;      // rShift, gShift, bShift, curveMix
            uniform vec4 uGrainPhase; // grain, phase, width, height
            varying vec2 vTexCoord;

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            void main() {
                float scale = max(uTone.x, 1.0);
                // Micro-overscan + sub-pixel UV shift disrupts block/DCT grid alignment cleanly
                vec2 uv = (vTexCoord - 0.5) / scale + 0.5 + vec2(0.0023, -0.0017);
                vec3 col = texture2D(uTexSampler, clamp(uv, 0.001, 0.999)).rgb;

                // Gentle contrast & brightness balance
                col = (col - 0.5) * uTone.y + 0.5 + uTone.w;
                col = clamp(col, 0.0, 1.0);

                // Subtle saturation adjust
                float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                col = mix(vec3(luma), col, uTone.z);

                // Soft S-curve + tiny channel shift breaks perceptual & histogram fingerprints
                vec3 smoothCol = col * col * (3.0 - 2.0 * col);
                col = mix(col, smoothCol, uShift.w);
                col += uShift.rgb;

                // Subtle spatiotemporal LSB dither breaks exact frame/block pixel hashes
                float n = hash12(vTexCoord * uGrainPhase.zw + vec2(uGrainPhase.y, uGrainPhase.y * 1.7));
                col += (n - 0.5) * uGrainPhase.x;

                gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
            }
        """
    }
}
