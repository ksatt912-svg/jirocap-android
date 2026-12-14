package com.jirocap.app.engine.audio

import kotlin.math.roundToInt

/**
 * Center-channel vocal attenuation (L-R side extraction + low-pass bass preservation)
 * for Dubbing mode so background SFX/BGM survive while original speech is suppressed.
 */
object VocalAttenuationDsp {
    fun attenuateStereoCenterVocals(interleavedStereo: ShortArray, vocalSuppression: Float = 0.85f): ShortArray {
        val frames = interleavedStereo.size / 2
        val out = ShortArray(frames)
        val alpha = 0.08f
        var lowPass = 0f
        for (i in 0 until frames) {
            val l = interleavedStereo[i * 2].toFloat()
            val r = interleavedStereo[i * 2 + 1].toFloat()
            val mid = (l + r) * 0.5f
            val side = (l - r) * 0.5f
            lowPass += alpha * (mid - lowPass)
            val residualMid = mid * (1f - vocalSuppression.coerceIn(0f, 1f))
            val mixed = side * 0.9f + lowPass * 0.45f + residualMid * 0.35f
            out[i] = mixed.roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }
}
