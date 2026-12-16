package com.jirocap.app.engine.video

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.TextureOverlay
import com.jirocap.app.data.local.AntiHashFilterMode
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.local.RenderConfigEntity

/**
 * Deterministic GPU effect stack builder:
 * Per-clip effects:
 *   1. DelogoGlEffect (in raw source coordinates via inverse-affine mapping)
 *   2. CropAndTransformGlEffect (aspect ratio, Fit/Fill, zoom/pan, video-only mirror, optional Freeze-Zoom)
 *   3. LivingGlassFrameGlEffect (StudioMax 3-layer glass frame if glass style chosen)
 * Composition-level effects (global timeline PTS):
 *   4. StyledFrameOverlay + TitleBannerOverlay + SubtitleBurnOverlay (crisp at final export resolution, never mirrored)
 */
@OptIn(UnstableApi::class)
object RenderEffectBuilder {

    fun buildClipVideoEffects(
        renderConfig: RenderConfigEntity,
        srcW: Int,
        srcH: Int,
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
            val sourceBoxes = previewBoxes.mapNotNull { box ->
                DelogoCoordinateMath.previewToSource(box, crop, srcW, srcH, outW, outH)
            }
            if (sourceBoxes.isNotEmpty()) {
                effects += DelogoGlEffect(sourceBoxes)
            }
        }

        // 2. Ratio Crop, Fit/Fill, Zoom/Pan, Video-only Mirror & Freeze-Zoom
        effects += CropAndTransformGlEffect(
            cropConfig = crop,
            exportResolution = exportRes,
            freezeZoomStart = freezeZoomStart,
            freezeZoomEnd = freezeZoomEnd,
            clipDurationUs = clipDurationUs
        )

        // 2b. Subtle pixel-hash breaking video filter (applied to video before glass border & crisp overlays)
        val antiHashMode = AntiHashFilterMode.fromId(renderConfig.antiHashFilterId)
        if (antiHashMode != AntiHashFilterMode.OFF) {
            effects += AntiHashFilterGlEffect(antiHashMode)
        }

        // 3. StudioMax 3-layer Living Glass Frame GPU shader (if glass style chosen)
        val frameStyle = FrameStyleMode.fromId(renderConfig.frameStyleId)
        val glassSpec = GlassFrameSpec.forStyle(frameStyle)
        if (glassSpec != null) {
            effects += LivingGlassFrameGlEffect(glassSpec)
        }

        return effects
    }

    /**
     * Composition-level crisp overlays that receive global composition `presentationTimeUs`
     * so subtitles stay accurately synchronized across all clips (Clip 0..N) and never duplicate bitmaps.
     */
    fun buildCompositionOverlays(
        context: Context,
        renderConfig: RenderConfigEntity,
        compositionSubtitleCues: List<TimedSubtitleCue>
    ): List<Effect> {
        val overlays = mutableListOf<TextureOverlay>()
        val frameStyle = FrameStyleMode.fromId(renderConfig.frameStyleId)
        if (frameStyle != FrameStyleMode.NONE && !frameStyle.isGlassShader) {
            overlays += StyledFrameOverlay(
                style = frameStyle,
                thicknessPx = renderConfig.frameBorderThicknessPx,
                customColorHex = renderConfig.frameBorderColorHex,
                cornerRadiusPx = renderConfig.frameCornerRadiusPx
            )
        }
        val hasFrame = frameStyle != FrameStyleMode.NONE
        val titleCfg = renderConfig.toTitleConfig()
        if (titleCfg.enabled && (titleCfg.text.isNotBlank() || titleCfg.showEpisodeTag)) {
            overlays += TitleBannerOverlay(context, titleCfg, hasFrame = hasFrame)
        }
        val logoCfg = renderConfig.toLogoConfig()
        if (logoCfg.enabled && !logoCfg.imagePath.isNullOrBlank()) {
            overlays += LogoBurnOverlay(logoCfg, hasFrame = hasFrame)
        }
        if (renderConfig.subtitleEnabled && compositionSubtitleCues.isNotEmpty()) {
            overlays += SubtitleBurnOverlay(context, compositionSubtitleCues, renderConfig)
        }
        return if (overlays.isNotEmpty()) listOf(OverlayEffect(overlays)) else emptyList()
    }
}
