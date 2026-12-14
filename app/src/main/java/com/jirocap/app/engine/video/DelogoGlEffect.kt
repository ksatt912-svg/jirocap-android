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
import com.jirocap.app.data.local.DelogoBox

/**
 * Hardware GPU Media3 GlEffect implementing:
 * - Mode 0 (DELOGO): FFmpeg vf_delogo 4-edge inverse-distance weighted bilinear interpolation
 *   with 3-tap outer-border averaging + soft feathering (no ugly dark rectangle!)
 * - Mode 1 (GAUSSIAN_BLUR): Real multi-tap 2D GPU pixel blur
 * - Mode 2 (MOSAIC): Real GPU pixelation blocks
 * - Mode 3 (DARK_BAR): Opt-in clean dark cover bar
 * Supports up to 4 simultaneous regions in raw source coordinates.
 */
@OptIn(UnstableApi::class)
class DelogoGlEffect(
    private val boxesInSourceSpace: List<DelogoBox>
) : GlEffect {
    private val clampedBoxes = boxesInSourceSpace.take(4).map { it.clamped() }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return DelogoShaderProgram(useHdr, clampedBoxes)
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = clampedBoxes.isEmpty()
}

@OptIn(UnstableApi::class)
private class DelogoShaderProgram(
    useHdr: Boolean,
    private val boxes: List<DelogoBox>
) : BaseGlShaderProgram(useHdr, 1) {

    private val glProgram: GlProgram
    private var frameW = 1280
    private var frameH = 720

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
        frameW = inputWidth.coerceAtLeast(1)
        frameH = inputHeight.coerceAtLeast(1)
        return Size(frameW, frameH)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform("uResolution", floatArrayOf(frameW.toFloat(), frameH.toFloat()))
            glProgram.setIntUniform("uBoxCount", boxes.size)

            val rects = FloatArray(16)
            val params = FloatArray(16)
            boxes.forEachIndexed { i, b ->
                // OpenGL texture v=0 is bottom, UI normalized y=0 is top -> flip Y cleanly
                val x0 = b.x
                val x1 = (b.x + b.w).coerceAtMost(1f)
                val y0 = (1f - (b.y + b.h)).coerceAtLeast(0f)
                val y1 = (1f - b.y).coerceAtMost(1f)
                rects[i * 4 + 0] = x0
                rects[i * 4 + 1] = y0
                rects[i * 4 + 2] = x1
                rects[i * 4 + 3] = y1

                params[i * 4 + 0] = b.mode.shaderCode.toFloat()
                params[i * 4 + 1] = b.strength
                params[i * 4 + 2] = b.feather
                params[i * 4 + 3] = 1f
            }
            glProgram.setFloatsUniform("uBoxes", rects)
            glProgram.setFloatsUniform("uParams", params)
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
            uniform vec2 uResolution;
            uniform int uBoxCount;
            uniform vec4 uBoxes[4];   // x0, y0, x1, y1 in GL UV
            uniform vec4 uParams[4];  // mode, strength, feather, enabled
            varying vec2 vTexCoord;

            vec3 sampleEdgeAvgX(float xEdge, float yPos, float dy) {
                vec3 c0 = texture2D(uTexSampler, clamp(vec2(xEdge, yPos - dy), 0.001, 0.999)).rgb;
                vec3 c1 = texture2D(uTexSampler, clamp(vec2(xEdge, yPos),      0.001, 0.999)).rgb;
                vec3 c2 = texture2D(uTexSampler, clamp(vec2(xEdge, yPos + dy), 0.001, 0.999)).rgb;
                return (c0 + c1 * 2.0 + c2) * 0.25;
            }

            vec3 sampleEdgeAvgY(float xPos, float yEdge, float dx) {
                vec3 c0 = texture2D(uTexSampler, clamp(vec2(xPos - dx, yEdge), 0.001, 0.999)).rgb;
                vec3 c1 = texture2D(uTexSampler, clamp(vec2(xPos,      yEdge), 0.001, 0.999)).rgb;
                vec3 c2 = texture2D(uTexSampler, clamp(vec2(xPos + dx, yEdge), 0.001, 0.999)).rgb;
                return (c0 + c1 * 2.0 + c2) * 0.25;
            }

            vec3 applyDelogo(vec2 uv, vec4 box, float strength) {
                vec2 px = 1.0 / max(uResolution, vec2(1.0));
                float pad = mix(2.0, 5.0, strength);
                float xL = max(0.001, box.x - px.x * pad);
                float xR = min(0.999, box.z + px.x * pad);
                float yB = max(0.001, box.y - px.y * pad);
                float yT = min(0.999, box.w + px.y * pad);

                float bw = max(box.z - box.x, px.x * 2.0);
                float bh = max(box.w - box.y, px.y * 2.0);
                float tx = clamp((uv.x - box.x) / bw, 0.0, 1.0);
                float ty = clamp((uv.y - box.y) / bh, 0.0, 1.0);

                vec3 cL = sampleEdgeAvgX(xL, uv.y, px.y * 2.0);
                vec3 cR = sampleEdgeAvgX(xR, uv.y, px.y * 2.0);
                vec3 cB = sampleEdgeAvgY(uv.x, yB, px.x * 2.0);
                vec3 cT = sampleEdgeAvgY(uv.x, yT, px.x * 2.0);

                vec3 interpH = mix(cL, cR, tx);
                vec3 interpV = mix(cB, cT, ty);

                // FFmpeg vf_delogo inverse-distance edge weights
                float dH = max(tx * (1.0 - tx), 0.001);
                float dV = max(ty * (1.0 - ty), 0.001);
                float wH = 1.0 / dH;
                float wV = 1.0 / dV;
                return (interpH * wH + interpV * wV) / (wH + wV);
            }

            vec3 applyGaussianBlur(vec2 uv, float strength) {
                vec2 stepUv = (mix(3.0, 14.0, strength)) / max(uResolution, vec2(1.0));
                vec3 sum = texture2D(uTexSampler, uv).rgb * 0.20;
                sum += texture2D(uTexSampler, clamp(uv + vec2( stepUv.x, 0.0), 0.001, 0.999)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-stepUv.x, 0.0), 0.001, 0.999)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0,  stepUv.y), 0.001, 0.999)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, -stepUv.y), 0.001, 0.999)).rgb * 0.11;
                sum += texture2D(uTexSampler, clamp(uv + vec2( stepUv.x,  stepUv.y) * 1.4, 0.001, 0.999)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-stepUv.x,  stepUv.y) * 1.4, 0.001, 0.999)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv + vec2( stepUv.x, -stepUv.y) * 1.4, 0.001, 0.999)).rgb * 0.09;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-stepUv.x, -stepUv.y) * 1.4, 0.001, 0.999)).rgb * 0.09;
                return sum;
            }

            vec3 applyMosaic(vec2 uv, float strength) {
                float cellPx = mix(6.0, 26.0, strength);
                vec2 grid = max(uResolution / cellPx, vec2(4.0));
                vec2 snapped = (floor(uv * grid) + 0.5) / grid;
                return texture2D(uTexSampler, clamp(snapped, 0.001, 0.999)).rgb;
            }

            void main() {
                vec4 base = texture2D(uTexSampler, vTexCoord);
                vec3 color = base.rgb;
                for (int i = 0; i < 4; i++) {
                    if (i >= uBoxCount) break;
                    vec4 box = uBoxes[i];
                    vec4 p = uParams[i];
                    if (vTexCoord.x >= box.x && vTexCoord.x <= box.z &&
                        vTexCoord.y >= box.y && vTexCoord.y <= box.w) {
                        float mode = p.x;
                        float strength = p.y;
                        float feather = max(p.z, 0.01);
                        float bw = max(box.z - box.x, 0.001);
                        float bh = max(box.w - box.y, 0.001);
                        float fx = min((vTexCoord.x - box.x) / (bw * feather), (box.z - vTexCoord.x) / (bw * feather));
                        float fy = min((vTexCoord.y - box.y) / (bh * feather), (box.w - vTexCoord.y) / (bh * feather));
                        float alpha = clamp(min(fx, fy), 0.0, 1.0);

                        vec3 effectColor;
                        if (mode < 0.5) {
                            effectColor = applyDelogo(vTexCoord, box, strength);
                        } else if (mode < 1.5) {
                            effectColor = applyGaussianBlur(vTexCoord, strength);
                        } else if (mode < 2.5) {
                            effectColor = applyMosaic(vTexCoord, strength);
                        } else {
                            effectColor = mix(color, vec3(0.04, 0.06, 0.11), mix(0.65, 0.95, strength));
                        }
                        color = mix(color, effectColor, alpha);
                    }
                }
                gl_FragColor = vec4(color, base.a);
            }
        """
    }
}
