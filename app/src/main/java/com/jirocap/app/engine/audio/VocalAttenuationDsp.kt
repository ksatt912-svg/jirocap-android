package com.jirocap.app.engine.audio

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Center-channel vocal attenuation (L-R side extraction + low-pass bass preservation)
 * for Dubbing mode so background SFX/BGM survive while original speech is suppressed.
 * Includes an adaptive ambience floor when source audio is dual-mono (L == R) so
 * non-dialogue gaps never collapse into dead silence.
 */
object VocalAttenuationDsp {
    fun attenuateStereoCenterVocals(interleavedStereo: ShortArray, vocalSuppression: Float = 0.85f): ShortArray =
        attenuateStereoCenterVocalsStateful(interleavedStereo, vocalSuppression, initialLowPass = 0f).first

    fun attenuateStereoCenterVocalsStateful(
        interleavedStereo: ShortArray,
        vocalSuppression: Float = 0.85f,
        initialLowPass: Float = 0f
    ): Pair<ShortArray, Float> {
        val frames = interleavedStereo.size / 2
        if (frames <= 0) return ShortArray(0) to initialLowPass
        val out = ShortArray(frames)
        val alpha = 0.08f
        var lowPass = initialLowPass
        val suppression = vocalSuppression.coerceIn(0f, 1f)

        var sumMidAbs = 0.0
        var sumSideAbs = 0.0
        for (i in 0 until frames) {
            val l = interleavedStereo[i * 2].toFloat()
            val r = interleavedStereo[i * 2 + 1].toFloat()
            sumMidAbs += abs((l + r) * 0.5f)
            sumSideAbs += abs((l - r) * 0.5f)
        }
        // Dual-mono (L ≈ R) has near-zero side channel; keep a softer residual mid floor so SFX/BGM survive
        val sideRatio = if (sumMidAbs > 1.0) (sumSideAbs / sumMidAbs).toFloat().coerceIn(0f, 1f) else 1f
        val residualGain = if (sideRatio < 0.12f) 0.55f else 0.35f

        for (i in 0 until frames) {
            val l = interleavedStereo[i * 2].toFloat()
            val r = interleavedStereo[i * 2 + 1].toFloat()
            val mid = (l + r) * 0.5f
            val side = (l - r) * 0.5f
            lowPass += alpha * (mid - lowPass)
            val residualMid = mid * (1f - suppression)
            val mixed = side * 0.9f + lowPass * 0.52f + residualMid * residualGain
            out[i] = mixed.roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out to lowPass
    }
}
