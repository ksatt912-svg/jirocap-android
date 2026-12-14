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
import com.jirocap.app.data.local.FrameStyleMode

/**
 * StudioMax VN-Editor style 3-layer moving glass frame border rendered in a single GPU pass with
 * 100% uniform pixel thickness across all 4 sides (both 16:9 and 9:16):
 *
 * 1. Layer 1 (Outer edge, Blur = 0): crisp sharp 1.0x live video rim when [outerClearEnabled] is true.
 * 2. Layer 2 (Middle glass ring): wide-zoomed ([bgZoom] 1.32x–1.35x) live moving video with smooth
 *    21-tap Gaussian blur and rounded outer corners.
 * 3. Layer 3 (Inner rounded window): crystal-clear 1.0x live video masked with rounded inner corners
 *    plus soft glass rim highlight.
 */
data class GlassFrameSpec(
    val outerInset: Float,
    val innerInset: Float,
    val cornerRadius: Float,
    val bgZoom: Float,
    val innerZoom: Float,
    val shiftX: Float,
    val shiftY: Float,
    val blurRadiusPx: Float,
    val frostMix: Float,
    val darkTint: Float,
    val rimStrength: Float,
    val outerClearEnabled: Boolean,
    val outerCornerRadius: Float = cornerRadius * 1.54f,
    val microGrainStrength: Float = 0.0f
) {
    companion object {
        fun forStyle(style: FrameStyleMode, microGrainEnabled: Boolean = false): GlassFrameSpec? {
            val grain = if (microGrainEnabled) 0.024f else 0.0f
            return when (style) {
                FrameStyleMode.GLASS_LIVING -> GlassFrameSpec(
                    outerInset = 0.021f,
                    innerInset = 0.052f,
                    cornerRadius = 0.026f,
                    outerCornerRadius = 0.040f,
                    bgZoom = 1.32f,
                    innerZoom = 1.00f,
                    shiftX = 0.003f,
                    shiftY = -0.003f,
                    blurRadiusPx = 15.0f,
                    frostMix = 0.0f,
                    darkTint = 0.0f,
                    rimStrength = 0.08f,
                    outerClearEnabled = true,
                    microGrainStrength = grain
                )
                FrameStyleMode.GLASS_FROSTED -> GlassFrameSpec(
                    outerInset = 0.0f,
                    innerInset = 0.050f,
                    cornerRadius = 0.028f,
                    outerCornerRadius = 0.042f,
                    bgZoom = 1.35f,
                    innerZoom = 1.00f,
                    shiftX = 0.003f,
                    shiftY = -0.003f,
                    blurRadiusPx = 18.0f,
                    frostMix = 0.08f,
                    darkTint = 0.04f,
                    rimStrength = 0.30f,
                    outerClearEnabled = false,
                    microGrainStrength = grain
                )
                FrameStyleMode.GLASS_DARK -> GlassFrameSpec(
                    outerInset = 0.021f,
                    innerInset = 0.052f,
                    cornerRadius = 0.026f,
                    outerCornerRadius = 0.040f,
                    bgZoom = 1.32f,
                    innerZoom = 1.00f,
                    shiftX = 0.003f,
                    shiftY = -0.003f,
                    blurRadiusPx = 16.0f,
                    frostMix = 0.02f,
                    darkTint = 0.32f,
                    rimStrength = 0.16f,
                    outerClearEnabled = true,
                    microGrainStrength = grain
                )
                else -> null
            }
        }
    }
}

@OptIn(UnstableApi::class)
class LivingGlassFrameGlEffect(
    private val spec: GlassFrameSpec
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        LivingGlassFrameShaderProgram(useHdr, spec)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
private class LivingGlassFrameShaderProgram(
    useHdr: Boolean,
    private val spec: GlassFrameSpec
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

    private val glProgram: GlProgram
    private var frameWidth: Int = 1280
    private var frameHeight: Int = 720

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
        frameWidth = inputWidth.coerceAtLeast(1)
        frameHeight = inputHeight.coerceAtLeast(1)
        return Size(frameWidth, frameHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform(
                "uResolution",
                floatArrayOf(frameWidth.toFloat(), frameHeight.toFloat())
            )
            glProgram.setFloatsUniform(
                "uGeometry",
                floatArrayOf(spec.outerInset, spec.innerInset, spec.cornerRadius, spec.outerCornerRadius)
            )
            glProgram.setFloatsUniform(
                "uInnerTransform",
                floatArrayOf(spec.shiftX, spec.shiftY, spec.bgZoom, spec.blurRadiusPx)
            )
            glProgram.setFloatsUniform(
                "uGlassStyle",
                floatArrayOf(
                    spec.frostMix,
                    spec.darkTint,
                    spec.rimStrength,
                    if (spec.outerClearEnabled) 1.0f else 0.0f
                )
            )
            val timeSeed = ((presentationTimeUs / 1_000L) % 10_000L) * 0.001f
            glProgram.setFloatsUniform(
                "uGrainParams",
                floatArrayOf(spec.microGrainStrength, timeSeed, spec.innerZoom, 0.0f)
            )
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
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
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

        private const val FRAGMENT_SHADER = """
precision mediump float;
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform vec4 uGeometry;       // x=outerInset, y=innerInset, z=innerCornerR, w=outerCornerR
uniform vec4 uInnerTransform; // x=shiftX, y=shiftY, z=bgZoom, w=blurRadiusPx
uniform vec4 uGlassStyle;     // x=frostMix, y=darkTint, z=rimStrength, w=outerClearEnabled
uniform vec4 uGrainParams;    // x=grainStrength, y=timeSeed, z=innerZoom, w=unused
varying vec2 vTexSamplingCoord;

float sdRoundedBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

vec2 clampUv(vec2 uv) {
    return clamp(uv, vec2(0.001), vec2(0.999));
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 sampleBlur(vec2 uv, vec2 texel, float radiusPx) {
    vec2 r1 = texel * (radiusPx * 0.42);
    vec2 r2 = texel * (radiusPx * 0.85);
    vec2 r3 = texel * (radiusPx * 1.30);
    vec3 sum = texture2D(uTexSampler, clampUv(uv)).rgb * 0.14;
    // Inner 4-tap diamond
    sum += texture2D(uTexSampler, clampUv(uv + vec2( r1.x,  r1.y) * 0.7071)).rgb * 0.085;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-r1.x,  r1.y) * 0.7071)).rgb * 0.085;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( r1.x, -r1.y) * 0.7071)).rgb * 0.085;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-r1.x, -r1.y) * 0.7071)).rgb * 0.085;
    // Mid 8-tap ring
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 1.0000 * r2.x,  0.0000 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-1.0000 * r2.x,  0.0000 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.0000 * r2.x,  1.0000 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.0000 * r2.x, -1.0000 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.7071 * r2.x,  0.7071 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-0.7071 * r2.x,  0.7071 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.7071 * r2.x, -0.7071 * r2.y))).rgb * 0.045;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-0.7071 * r2.x, -0.7071 * r2.y))).rgb * 0.045;
    // Outer 8-tap soft halo ring
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.9239 * r3.x,  0.3827 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-0.9239 * r3.x,  0.3827 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.9239 * r3.x, -0.3827 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-0.9239 * r3.x, -0.3827 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.3827 * r3.x,  0.9239 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-0.3827 * r3.x,  0.9239 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2( 0.3827 * r3.x, -0.9239 * r3.y))).rgb * 0.020;
    sum += texture2D(uTexSampler, clampUv(uv + vec2(-0.3827 * r3.x, -0.9239 * r3.y))).rgb * 0.020;
    return sum;
}

void main() {
    vec2 uv = vTexSamplingCoord;
    float minDim = max(1.0, min(uResolution.x, uResolution.y));
    vec2 aspect = uResolution / minDim;
    vec2 p = (uv - 0.5) * aspect;
    vec2 halfExtents = 0.5 * aspect;

    // 100% uniform pixel thickness across all 4 sides (top, bottom, left, right) on both 16:9 and 9:16
    float outerInset = uGeometry.x;
    float innerInset = uGeometry.y;
    float innerCornerR = uGeometry.z;
    float outerCornerR = uGeometry.w;

    vec2 innerShift = uInnerTransform.xy;
    float bgZoom = max(1.0, uInnerTransform.z);
    float blurPx = uInnerTransform.w * (minDim / 720.0);

    float frostMix = uGlassStyle.x;
    float darkTint = uGlassStyle.y;
    float rimStrength = uGlassStyle.z;
    float outerClearEnabled = uGlassStyle.w;

    float grainStrength = uGrainParams.x;
    float timeSeed = uGrainParams.y;
    float innerZoom = max(1.0, uGrainParams.z);

    float dOuter = sdRoundedBox(p, halfExtents - vec2(outerInset), outerCornerR);
    float dInner = sdRoundedBox(p, halfExtents - vec2(innerInset), innerCornerR);

    float aa = 1.5 / minDim;
    vec2 texel = 1.0 / max(uResolution, vec2(1.0));

    float insideInner = 1.0 - smoothstep(-aa, aa, dInner);
    vec3 color;

    if (insideInner >= 0.999) {
        // Fast path: inside inner crystal-clear 1.0x video window
        vec2 innerUv = clampUv((uv - 0.5) / innerZoom + 0.5 + innerShift);
        color = texture2D(uTexSampler, innerUv).rgb;
    } else {
        // Layer 1: Crisp 1.0x live video outer rim (Blur = 0)
        vec3 clearOuter = texture2D(uTexSampler, clampUv(uv)).rgb;

        // Layer 2: Wide-zoomed 1.32x–1.35x moving video with 21-tap Gaussian blur
        vec2 glassUv = clampUv((uv - 0.5) / bgZoom + 0.5);
        vec3 blurred = sampleBlur(glassUv, texel, blurPx);
        vec3 frosted = mix(blurred, vec3(1.0), frostMix);
        frosted = mix(frosted, vec3(0.04, 0.06, 0.10), darkTint);

        float insideOuter = (outerClearEnabled > 0.5) ? (1.0 - smoothstep(-aa, aa, dOuter)) : 1.0;
        vec3 frameBand = mix(clearOuter, frosted, insideOuter);

        // Layer 3: Inner sharp 1.0x video window composited cleanly on top
        vec2 innerUv = clampUv((uv - 0.5) / innerZoom + 0.5 + innerShift);
        vec3 innerSharp = texture2D(uTexSampler, innerUv).rgb;
        color = mix(frameBand, innerSharp, insideInner);
    }

    // Soft glass rim edge highlight
    if (rimStrength > 0.01) {
        float rimWidth = max(aa * 1.6, 1.5 / minDim);
        float rimMask = 1.0 - smoothstep(0.0, rimWidth, abs(dInner));
        color = mix(color, vec3(0.95, 0.97, 1.0), rimMask * rimStrength * 0.55);
    }

    // Optional time-varying GPU micro-grain
    if (grainStrength > 0.001) {
        float n = hash12(gl_FragCoord.xy + vec2(timeSeed * 17.3, timeSeed * 31.7));
        color = clamp(color + (n - 0.5) * grainStrength, 0.0, 1.0);
    }

    gl_FragColor = vec4(color, 1.0);
}
"""
    }
}
