package com.jirocap.app.engine.video

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.TextureOverlay
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.local.RenderConfigEntity

/**
 * Deterministic GPU effect stack builder:
 * 1. DelogoGlEffect (in raw source coordinates via inverse-affine mapping)
 * 2. CropAndTransformGlEffect (aspect ratio, Fit/Fill, zoom/pan, video-only mirror, optional Freeze-Zoom)
 * 3. FrameShaderGlEffect / StyledFrameOverlay
 * 4. TitleBannerOverlay & SubtitleBurnOverlay (crisp at final export resolution, never mirrored)
 */
@OptIn(UnstableApi::class)
object RenderEffectBuilder {

    fun buildClipVideoEffects(
        context: Context,
        renderConfig: RenderConfigEntity,
        srcW: Int,
        srcH: Int,
        subtitleCues: List<TimedSubtitleCue>,
        freezeZoomStart: Float = 1.0f,
        freezeZoomEnd: Float = 1.0f,
        clipDurationUs: Long = 1_500_000L
    ): List<Effect> {
        val effects = mutableListOf<Effect>()
        val crop = renderConfig.toCropConfig()
        val exportRes = ExportResolution.fromId(renderConfig.exportResolutionId)
        val (outW, outH) = DelogoCoordinateMath.resolveOutputSize(srcW, srcH, crop.aspectRatio, exportRes)

        // 1. Delogo in raw source texture space (BEFORE Fit blurred backdrop, Mirror, or Freeze-Zoom)
        val previewBoxes = renderConfig.toDelogoBoxes()
        if (previewBoxes.isNotEmpty()) {
            val sourceBoxes = previewBoxes.map { box ->
                DelogoCoordinateMath.previewToSource(box, crop, srcW, srcH, outW, outH)
            }
            effects += DelogoGlEffect(sourceBoxes)
        }

        // 2. Ratio Crop, Fit/Fill, Zoom/Pan, Video-only Mirror & Freeze-Zoom
        effects += CropAndTransformGlEffect(
            cropConfig = crop,
            exportResolution = exportRes,
            freezeZoomStart = freezeZoomStart,
            freezeZoomEnd = freezeZoomEnd,
            clipDurationUs = clipDurationUs
        )

        // 3. Glass Frame GPU shader (if glass style chosen)
        val frameStyle = FrameStyleMode.fromId(renderConfig.frameStyleId)
        if (frameStyle.isGlassShader) {
            effects += GlassFrameGlEffect(frameStyle)
        }

        // 4. Crisp Overlays on top: Non-glass Border + Title Banner + Burned Subtitles
        val overlays = mutableListOf<TextureOverlay>()
        if (frameStyle != FrameStyleMode.NONE && !frameStyle.isGlassShader) {
            overlays += StyledFrameOverlay(
                style = frameStyle,
                thicknessPx = renderConfig.frameBorderThicknessPx,
                customColorHex = renderConfig.frameBorderColorHex,
                cornerRadiusPx = renderConfig.frameCornerRadiusPx
            )
        }
        val titleCfg = renderConfig.toTitleConfig()
        if (titleCfg.enabled && (titleCfg.text.isNotBlank() || titleCfg.showEpisodeTag)) {
            overlays += TitleBannerOverlay(context, titleCfg)
        }
        if (renderConfig.subtitleEnabled && subtitleCues.isNotEmpty()) {
            overlays += SubtitleBurnOverlay(context, subtitleCues, renderConfig)
        }
        if (overlays.isNotEmpty()) {
            effects += OverlayEffect(overlays)
        }

        return effects
    }
}
