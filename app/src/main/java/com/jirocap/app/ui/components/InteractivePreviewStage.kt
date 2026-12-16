package com.jirocap.app.ui.components

import android.net.Uri
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import com.jirocap.app.data.local.AntiHashFilterMode
import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.ScaleFitMode
import com.jirocap.app.engine.video.GlassFrameSpec
import com.jirocap.app.engine.video.LogoBurnOverlay
import com.jirocap.app.engine.video.SubtitleCueSplitter
import com.jirocap.app.engine.video.TitleBannerOverlay
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive WYSIWYG Preview Stage (v1.0.3):
 * - Uses TextureView (exoPlayer.setVideoTextureView) instead of SurfaceView so HyperOS / Android
 *   honors Compose graphicsLayer Zoom, Pan, Mirror, Fit/Fill, and rounded clipping with zero black-box offset.
 * - Draws a crisp Export Frame Guideline (border + corner brackets + ratio badge) for the exact output ratio.
 * - Renders Delogo/Blur boxes at true percentage dimensions (down to 1.5% height) with floating outside handles.
 * - Previews StudioMax 3-layer Living Glass / Frosted Glass / Obsidian Glass frames matching GPU export geometry.
 */
@Composable
fun InteractivePreviewStage(
    videoPath: String,
    srcWidth: Int,
    srcHeight: Int,
    renderConfig: RenderConfigEntity,
    seekToMs: Long?,
    onSeekConsumed: () -> Unit,
    selectedBoxId: String?,
    onSelectBox: (String) -> Unit,
    onUpdateBoxes: (List<DelogoBox>) -> Unit,
    onUpdatePanZoom: (zoom: Float, panX: Float, panY: Float) -> Unit,
    onUpdateTitlePos: (x: Float, y: Float) -> Unit,
    onUpdateLogoPos: (x: Float, y: Float) -> Unit = { _, _ -> },
    onUpdateSubtitleY: (y: Float) -> Unit,
    onDragActiveChanged: (Boolean) -> Unit = {},
    sampleSubtitle: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    var isPlaying by remember { mutableStateOf(false) }
    var decodedVideoW by remember(videoPath, srcWidth) { mutableIntStateOf(srcWidth.coerceAtLeast(16)) }
    var decodedVideoH by remember(videoPath, srcHeight) { mutableIntStateOf(srcHeight.coerceAtLeast(16)) }
    var attachedTextureView by remember(videoPath) { mutableStateOf<TextureView?>(null) }

    val exoPlayer = remember(videoPath) {
        ExoPlayer.Builder(context).build().apply {
            val file = File(videoPath)
            if (file.exists()) {
                setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                prepare()
            }
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    decodedVideoW = videoSize.width
                    decodedVideoH = videoSize.height
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            attachedTextureView?.let { exoPlayer.clearVideoTextureView(it) }
            exoPlayer.release()
        }
    }

    LaunchedEffect(seekToMs) {
        if (seekToMs != null) {
            exoPlayer.seekTo(seekToMs)
            exoPlayer.playWhenReady = true
            isPlaying = true
            onSeekConsumed()
        }
    }

    val ratioMode = AspectRatioMode.fromId(renderConfig.aspectRatioId)
    val scaleMode = ScaleFitMode.fromId(renderConfig.scaleFitModeId)
    val antiHashMode = AntiHashFilterMode.fromId(renderConfig.antiHashFilterId)
    val videoAspect = (decodedVideoW.toFloat() / decodedVideoH.coerceAtLeast(1).toFloat()).coerceIn(0.2f, 5.0f)
    val previewAspect = when (ratioMode) {
        AspectRatioMode.ORIGINAL -> videoAspect
        else -> ratioMode.ratioWidth.toFloat() / ratioMode.ratioHeight.toFloat()
    }
    val stageMaxHeight = when {
        previewAspect >= 1.25f -> 232.dp
        previewAspect >= 0.78f -> 296.dp
        else -> 348.dp
    }

    val persistedBoxes = remember(renderConfig.delogoBoxesJson) { renderConfig.toDelogoBoxes() }
    val persistedTitle = remember(renderConfig.titleConfigJson) { renderConfig.toTitleConfig() }
    val persistedLogo = remember(renderConfig.logoConfigJson) { renderConfig.toLogoConfig() }
    val logoBitmap: ImageBitmap? = remember(persistedLogo.imagePath) {
        val path = persistedLogo.imagePath
        if (!path.isNullOrBlank() && File(path).exists()) {
            LogoBurnOverlay.decodeSampledBitmap(path, 512)?.asImageBitmap()
        } else null
    }
    val titleFontFamily: FontFamily = remember(persistedTitle.fontName, persistedTitle.customFontPath) {
        val tf = TitleBannerOverlay.resolveTypeface(context, persistedTitle.fontName, persistedTitle.customFontPath)
        FontFamily(tf)
    }
    val frameStyle = FrameStyleMode.fromId(renderConfig.frameStyleId)
    val glassSpec = remember(frameStyle) { GlassFrameSpec.forStyle(frameStyle) }
    val frameColor = if (frameStyle == FrameStyleMode.SOLID_BORDER || frameStyle == FrameStyleMode.ROUNDED_BORDER) {
        Color(renderConfig.frameBorderColorHex.toInt())
    } else {
        Color(frameStyle.accentHex.toInt())
    }

    // Local 120fps draft states — never fight Room emissions mid-drag
    var isBoxGestureActive by remember { mutableStateOf(false) }
    var draftBoxes by remember { mutableStateOf(persistedBoxes) }
    LaunchedEffect(persistedBoxes, isBoxGestureActive) {
        if (!isBoxGestureActive) draftBoxes = persistedBoxes
    }

    var isPanZoomDirty by remember { mutableStateOf(false) }
    var draftZoom by remember { mutableFloatStateOf(renderConfig.zoom) }
    var draftPanX by remember { mutableFloatStateOf(renderConfig.panX) }
    var draftPanY by remember { mutableFloatStateOf(renderConfig.panY) }
    LaunchedEffect(renderConfig.zoom, renderConfig.panX, renderConfig.panY) {
        if (!isPanZoomDirty) {
            draftZoom = renderConfig.zoom
            draftPanX = renderConfig.panX
            draftPanY = renderConfig.panY
        }
    }
    LaunchedEffect(draftZoom, draftPanX, draftPanY, isPanZoomDirty) {
        if (isPanZoomDirty) {
            delay(160L)
            onUpdatePanZoom(draftZoom, draftPanX, draftPanY)
            isPanZoomDirty = false
        }
    }

    var isTitleDragging by remember { mutableStateOf(false) }
    var draftTitleX by remember { mutableFloatStateOf(persistedTitle.posX) }
    var draftTitleY by remember { mutableFloatStateOf(persistedTitle.posY) }
    LaunchedEffect(persistedTitle.posX, persistedTitle.posY, isTitleDragging) {
        if (!isTitleDragging) {
            draftTitleX = persistedTitle.posX
            draftTitleY = persistedTitle.posY
        }
    }

    var isLogoDragging by remember { mutableStateOf(false) }
    var draftLogoX by remember { mutableFloatStateOf(persistedLogo.posX) }
    var draftLogoY by remember { mutableFloatStateOf(persistedLogo.posY) }
    LaunchedEffect(persistedLogo.posX, persistedLogo.posY, isLogoDragging) {
        if (!isLogoDragging) {
            draftLogoX = persistedLogo.posX
            draftLogoY = persistedLogo.posY
        }
    }

    var isSubDragging by remember { mutableStateOf(false) }
    var draftSubY by remember { mutableFloatStateOf(renderConfig.subtitlePosY) }
    LaunchedEffect(renderConfig.subtitlePosY, isSubDragging) {
        if (!isSubDragging) {
            draftSubY = renderConfig.subtitlePosY
        }
    }

    val latestOnSelectBox by rememberUpdatedState(onSelectBox)
    val latestOnUpdateBoxes by rememberUpdatedState(onUpdateBoxes)
    val latestOnUpdateTitlePos by rememberUpdatedState(onUpdateTitlePos)
    val latestOnUpdateLogoPos by rememberUpdatedState(onUpdateLogoPos)
    val latestOnUpdateSubtitleY by rememberUpdatedState(onUpdateSubtitleY)
    val latestOnDragActiveChanged by rememberUpdatedState(onDragActiveChanged)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Dark matte stage surround so non-16:9 export frames stand out cleanly
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF060A14))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(14.dp))
                .padding(vertical = 8.dp, horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = stageMaxHeight)
                    .aspectRatio(previewAspect, matchHeightConstraintsFirst = previewAspect < 1.05f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(renderConfig.canvasBgColorHex.toInt()))
            ) {
                val stageW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
                val stageH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
                val latestStageW by rememberUpdatedState(stageW)
                val latestStageH by rememberUpdatedState(stageH)

                // Exact TextureView sizing to match CropAndTransformGlEffect Fill vs Fit
                val (tvWPx, tvHPx) = remember(stageW, stageH, videoAspect, previewAspect, scaleMode) {
                    when (scaleMode) {
                        ScaleFitMode.FILL_CROP -> {
                            if (videoAspect > previewAspect) {
                                (stageH * videoAspect) to stageH
                            } else {
                                stageW to (stageW / videoAspect)
                            }
                        }
                        ScaleFitMode.FIT_BLUR, ScaleFitMode.FIT_SOLID -> {
                            if (videoAspect > previewAspect) {
                                stageW to (stageW / videoAspect)
                            } else {
                                (stageH * videoAspect) to stageH
                            }
                        }
                    }
                }
                val tvWDp = with(density) { tvWPx.toDp() }
                val tvHDp = with(density) { tvHPx.toDp() }

                // Subtle frosted letterbox hint when FIT_BLUR is active
                if (scaleMode == ScaleFitMode.FIT_BLUR) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xFF111C33), Color(0xFF0A1020), Color(0xFF111C33))
                                )
                            )
                    )
                }

                // TextureView video layer with 1-finger pan + 2-finger pinch zoom + video-only mirror
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoomChange, _ ->
                                if (abs(zoomChange - 1f) > 0.001f || abs(pan.x) > 0.2f || abs(pan.y) > 0.2f) {
                                    isPanZoomDirty = true
                                    draftZoom = (draftZoom * zoomChange).coerceIn(0.6f, 3.5f)
                                    draftPanX = (draftPanX + pan.x / latestStageW).coerceIn(-0.45f, 0.45f)
                                    draftPanY = (draftPanY + pan.y / latestStageH).coerceIn(-0.45f, 0.45f)
                                }
                            }
                        }
                        .graphicsLayer {
                            val totalPreviewZoom = draftZoom * antiHashMode.microScale
                            scaleX = totalPreviewZoom * if (renderConfig.mirrorVideoOnly) -1f else 1f
                            scaleY = totalPreviewZoom
                            translationX = draftPanX * stageW
                            translationY = draftPanY * stageH
                        },
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                exoPlayer.setVideoTextureView(this)
                                attachedTextureView = this
                            }
                        },
                        update = { tv ->
                            if (attachedTextureView !== tv) {
                                exoPlayer.setVideoTextureView(tv)
                                attachedTextureView = tv
                            }
                        },
                        onRelease = { tv ->
                            exoPlayer.clearVideoTextureView(tv)
                            if (attachedTextureView === tv) attachedTextureView = null
                        },
                        modifier = Modifier.requiredSize(tvWDp, tvHDp)
                    )
                }

                // Frame / Border visual preview (3-Layer StudioMax Living Glass OR Styled Border)
                if (glassSpec != null) {
                    LivingGlassPreviewOverlay(
                        spec = glassSpec,
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (frameStyle != FrameStyleMode.NONE) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .border(
                                width = (renderConfig.frameBorderThicknessPx / 3).coerceIn(2, 10).dp,
                                color = frameColor,
                                shape = RoundedCornerShape((renderConfig.frameCornerRadiusPx / 2).coerceIn(0, 20).dp)
                            )
                    )
                }

                // Export Frame Guideline (crisp perimeter + 4 corner brackets + rule-of-thirds while panning)
                ExportFrameGuidelineOverlay(
                    showRuleOfThirds = isPanZoomDirty,
                    modifier = Modifier.fillMaxSize()
                )

                // Compact top-left Ratio + Fit/Fill badge
                Surface(
                    color = Color(0xB8080E1C),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                ) {
                    Text(
                        text = "${ratioMode.label} · ${if (scaleMode == ScaleFitMode.FILL_CROP) "FILL" else "FIT"}",
                        color = Color(0xFF7DD3FC),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }

                // True-scale Delogo / Blur Boxes (down to 1.5% height) + Floating Outside 44dp Handles
                val handleTouchPx = with(density) { 44.dp.toPx() }
                val minHitHeightPx = with(density) { 28.dp.toPx() }
                val labelHeightPx = with(density) { 18.dp.toPx() }

                draftBoxes.forEach { box ->
                    val isSelected = box.id == selectedBoxId
                    val xPx = (box.x * stageW).roundToInt()
                    val yPx = (box.y * stageH).roundToInt()
                    val exactWPx = (box.w * stageW).coerceAtLeast(with(density) { 12.dp.toPx() })
                    val exactHPx = (box.h * stageH).coerceAtLeast(with(density) { 4.dp.toPx() })
                    val exactWDp = with(density) { exactWPx.toDp() }
                    val exactHDp = with(density) { exactHPx.toDp() }

                    // Visual Delogo box rendered at exact percentage width & height (zero 52dp inflation)
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(xPx, yPx) }
                            .size(exactWDp, exactHDp)
                            .background(
                                color = if (isSelected) Color(0x5238BDF8) else Color(0x40F59E0B),
                                shape = RoundedCornerShape(3.dp)
                            )
                            .border(
                                width = if (isSelected) 2.dp else 1.25.dp,
                                color = if (isSelected) Color(0xFF38BDF8) else Color(0xFFF59E0B),
                                shape = RoundedCornerShape(3.dp)
                            )
                    )

                    // Invisible comfortable drag hit target centered on the box (so even a 1.5% strip drags easily)
                    val hitHPx = exactHPx.coerceAtLeast(minHitHeightPx)
                    val hitWPx = exactWPx.coerceAtLeast(minHitHeightPx)
                    val hitOffsetX = (xPx - ((hitWPx - exactWPx) / 2f)).roundToInt().coerceIn(0, (stageW - hitWPx).roundToInt().coerceAtLeast(0))
                    val hitOffsetY = (yPx - ((hitHPx - exactHPx) / 2f)).roundToInt().coerceIn(0, (stageH - hitHPx).roundToInt().coerceAtLeast(0))
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(hitOffsetX, hitOffsetY) }
                            .size(with(density) { hitWPx.toDp() }, with(density) { hitHPx.toDp() })
                            .pointerInput("drag_${box.id}") {
                                var curX = 0f
                                var curY = 0f
                                detectDragGestures(
                                    onDragStart = {
                                        isBoxGestureActive = true
                                        latestOnDragActiveChanged(true)
                                        latestOnSelectBox(box.id)
                                        val found = draftBoxes.firstOrNull { it.id == box.id }
                                        curX = found?.x ?: box.x
                                        curY = found?.y ?: box.y
                                    },
                                    onDragEnd = {
                                        isBoxGestureActive = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateBoxes(draftBoxes)
                                    },
                                    onDragCancel = {
                                        isBoxGestureActive = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateBoxes(draftBoxes)
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    curX += drag.x / latestStageW
                                    curY += drag.y / latestStageH
                                    draftBoxes = draftBoxes.map { item ->
                                        if (item.id == box.id) {
                                            item.copy(x = curX, y = curY).clamped()
                                        } else item
                                    }
                                }
                            }
                    )

                    // Floating Mode & Dimension pill outside top-left of box (or below if near top edge)
                    val tagY = if (yPx > labelHeightPx + 4f) {
                        (yPx - labelHeightPx - 2f).roundToInt()
                    } else {
                        (yPx + exactHPx + 3f).roundToInt().coerceAtMost((stageH - labelHeightPx).roundToInt().coerceAtLeast(0))
                    }
                    Text(
                        text = "${box.mode.id.uppercase()} ${String.format("%.0f", box.w * 100f)}×${String.format("%.1f", box.h * 100f)}%",
                        color = Color.White,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .offset { IntOffset(xPx.coerceIn(0, (stageW - 96f).roundToInt().coerceAtLeast(0)), tagY) }
                            .background(Color(0xCC0A1020), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )

                    // Floating Delete handle OUTSIDE top-right corner (clamped inside stage bounds)
                    val delX = (xPx + exactWPx - handleTouchPx * 0.25f)
                        .roundToInt()
                        .coerceIn(0, (stageW - handleTouchPx).roundToInt().coerceAtLeast(0))
                    val delY = (yPx - handleTouchPx * 0.78f)
                        .roundToInt()
                        .coerceIn(0, (stageH - handleTouchPx).roundToInt().coerceAtLeast(0))

                    IconButton(
                        onClick = {
                            val next = draftBoxes.filterNot { it.id == box.id }
                            draftBoxes = next
                            latestOnUpdateBoxes(next)
                        },
                        modifier = Modifier
                            .offset { IntOffset(delX, delY) }
                            .size(44.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .background(Color(0xEEEF4444), CircleShape)
                                .border(1.5.dp, Color(0xFF0A1020), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Remove Delogo Box",
                                tint = Color.White,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }

                    // Floating Resize handle OUTSIDE bottom-right corner (separated from delete even on 1.5% strips)
                    val resX = (xPx + exactWPx - handleTouchPx * 0.20f)
                        .roundToInt()
                        .coerceIn(0, (stageW - handleTouchPx).roundToInt().coerceAtLeast(0))
                    val rawResY = (yPx + exactHPx - handleTouchPx * 0.20f).roundToInt()
                    val minResY = if (abs(resX - delX) < handleTouchPx * 0.8f) {
                        (delY + (handleTouchPx * 0.72f).roundToInt())
                    } else 0
                    val resY = rawResY
                        .coerceAtLeast(minResY)
                        .coerceIn(0, (stageH - handleTouchPx).roundToInt().coerceAtLeast(0))

                    Box(
                        modifier = Modifier
                            .offset { IntOffset(resX, resY) }
                            .size(44.dp)
                            .pointerInput("resize_${box.id}") {
                                var curW = 0f
                                var curH = 0f
                                detectDragGestures(
                                    onDragStart = {
                                        isBoxGestureActive = true
                                        latestOnDragActiveChanged(true)
                                        latestOnSelectBox(box.id)
                                        val found = draftBoxes.firstOrNull { it.id == box.id }
                                        curW = found?.w ?: box.w
                                        curH = found?.h ?: box.h
                                    },
                                    onDragEnd = {
                                        isBoxGestureActive = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateBoxes(draftBoxes)
                                    },
                                    onDragCancel = {
                                        isBoxGestureActive = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateBoxes(draftBoxes)
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    curW += drag.x / latestStageW
                                    curH += drag.y / latestStageH
                                    draftBoxes = draftBoxes.map { item ->
                                        if (item.id == box.id) {
                                            item.copy(
                                                w = curW.coerceIn(0.03f, (1f - item.x).coerceAtLeast(0.03f)),
                                                h = curH.coerceIn(0.015f, (1f - item.y).coerceAtLeast(0.015f))
                                            ).clamped()
                                        } else item
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .background(Color(0xFFF59E0B), CircleShape)
                                .border(1.5.dp, Color(0xFF0A1020), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.OpenWith,
                                contentDescription = "Resize Delogo Box",
                                tint = Color.Black,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }

                // Draggable Title Banner Preview (NOT mirrored, 120fps local state, exact export scale & bounds)
                if (persistedTitle.enabled && (persistedTitle.text.isNotBlank() || persistedTitle.showEpisodeTag)) {
                    val minStagePx = min(stageW, stageH)
                    val combined = buildString {
                        if (persistedTitle.showEpisodeTag) append(persistedTitle.formatEpisodeTag())
                        if (persistedTitle.showEpisodeTag && persistedTitle.text.isNotBlank()) append(" · ")
                        append(persistedTitle.text.trim())
                    }
                    val titleTextPx = (persistedTitle.fontSizeSp * 1.42f * (minStagePx / 720f))
                        .coerceIn(with(density) { 8.5.sp.toPx() }, with(density) { 22.sp.toPx() })
                    val titleFontSp = with(density) { titleTextPx.toSp() }
                    val maxTitleWidthDp = with(density) { (stageW * persistedTitle.maxWidthFraction).toDp() }
                    val titleTextAlign = when (persistedTitle.textAlign) {
                        "left" -> TextAlign.Start
                        "right" -> TextAlign.End
                        else -> TextAlign.Center
                    }
                    val titlePadPx = if (frameStyle != FrameStyleMode.NONE) (stageW * 0.045f).roundToInt() else (stageW * 0.02f).roundToInt()
                    var titleBoxSize by remember { mutableStateOf(IntSize.Zero) }
                    Surface(
                        color = if (persistedTitle.bgOpacity > 0.02f) {
                            Color(persistedTitle.bgColorHex.toInt()).copy(alpha = persistedTitle.bgOpacity)
                        } else Color.Transparent,
                        shape = RoundedCornerShape(7.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset {
                                val w = titleBoxSize.width
                                val h = titleBoxSize.height
                                val minX = titlePadPx
                                val maxX = (stageW.roundToInt() - w - titlePadPx).coerceAtLeast(minX)
                                val minY = titlePadPx
                                val maxY = (stageH.roundToInt() - h - titlePadPx).coerceAtLeast(minY)
                                val cx = (draftTitleX * stageW - w * 0.5f).roundToInt().coerceIn(minX, maxX)
                                val cy = (draftTitleY * stageH - h * 0.5f).roundToInt().coerceIn(minY, maxY)
                                IntOffset(cx, cy)
                            }
                            .onSizeChanged { titleBoxSize = it }
                            .widthIn(max = maxTitleWidthDp)
                            .border(
                                width = if (isTitleDragging) 1.5.dp else 0.8.dp,
                                color = if (isTitleDragging) Color(0xFF38BDF8) else Color(0x80FFD84D),
                                shape = RoundedCornerShape(7.dp)
                            )
                            .pointerInput("title_drag") {
                                detectDragGestures(
                                    onDragStart = {
                                        isTitleDragging = true
                                        latestOnDragActiveChanged(true)
                                    },
                                    onDragEnd = {
                                        isTitleDragging = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateTitlePos(draftTitleX, draftTitleY)
                                    },
                                    onDragCancel = {
                                        isTitleDragging = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateTitlePos(draftTitleX, draftTitleY)
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    draftTitleX = (draftTitleX + drag.x / latestStageW).coerceIn(0.04f, 0.96f)
                                    draftTitleY = (draftTitleY + drag.y / latestStageH).coerceIn(0.04f, 0.96f)
                                }
                            }
                    ) {
                        val titleHasStroke = android.graphics.Color.alpha(persistedTitle.strokeColorHex.toInt()) > 0
                        val baseTitleStyle = TextStyle(
                            fontFamily = titleFontFamily,
                            fontSize = titleFontSp,
                            lineHeight = titleFontSp * 1.26f,
                            fontWeight = FontWeight.Bold,
                            textAlign = titleTextAlign
                        )
                        Box(modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)) {
                            if (titleHasStroke) {
                                Text(
                                    text = combined,
                                    color = Color(persistedTitle.strokeColorHex.toInt()),
                                    style = baseTitleStyle.copy(
                                        drawStyle = Stroke(
                                            width = (titleTextPx * 0.14f).coerceIn(2.5f, 7f),
                                            join = StrokeJoin.Round,
                                            cap = StrokeCap.Round
                                        )
                                    )
                                )
                            }
                            Text(
                                text = combined,
                                color = Color(persistedTitle.textColorHex.toInt()),
                                style = baseTitleStyle.copy(
                                    shadow = Shadow(
                                        color = Color(persistedTitle.strokeColorHex.toInt()).copy(alpha = 0.85f),
                                        offset = Offset(0f, 1f),
                                        blurRadius = 2.5f
                                    )
                                )
                            )
                        }
                    }
                }

                // Draggable Logo Preview (NOT mirrored, 120fps local state, exact export size & alpha)
                if (persistedLogo.enabled && logoBitmap != null) {
                    val minStagePx = min(stageW, stageH)
                    val targetBasePx = (minStagePx * persistedLogo.sizeFraction).coerceIn(14f, minStagePx * 0.40f)
                    val imgAspect = logoBitmap.width.toFloat() / logoBitmap.height.coerceAtLeast(1).toFloat()
                    val (logoWPx, logoHPx) = if (imgAspect >= 1f) {
                        (targetBasePx * imgAspect).coerceAtMost(stageW * 0.55f) to targetBasePx
                    } else {
                        targetBasePx to (targetBasePx / imgAspect).coerceAtMost(stageH * 0.55f)
                    }
                    val logoWDp = with(density) { logoWPx.toDp() }
                    val logoHDp = with(density) { logoHPx.toDp() }
                    val logoPadPx = if (frameStyle != FrameStyleMode.NONE) (stageW * 0.045f).roundToInt() else (stageW * 0.02f).roundToInt()
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset {
                                val w = logoWPx.roundToInt()
                                val h = logoHPx.roundToInt()
                                val minX = logoPadPx
                                val maxX = (stageW.roundToInt() - w - logoPadPx).coerceAtLeast(minX)
                                val minY = logoPadPx
                                val maxY = (stageH.roundToInt() - h - logoPadPx).coerceAtLeast(minY)
                                val cx = (draftLogoX * stageW - w * 0.5f).roundToInt().coerceIn(minX, maxX)
                                val cy = (draftLogoY * stageH - h * 0.5f).roundToInt().coerceIn(minY, maxY)
                                IntOffset(cx, cy)
                            }
                            .size(logoWDp, logoHDp)
                            .then(
                                if (isLogoDragging) Modifier.border(1.5.dp, Color(0xFF38BDF8), RoundedCornerShape(6.dp))
                                else Modifier
                            )
                            .pointerInput("logo_drag") {
                                detectDragGestures(
                                    onDragStart = {
                                        isLogoDragging = true
                                        latestOnDragActiveChanged(true)
                                    },
                                    onDragEnd = {
                                        isLogoDragging = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateLogoPos(draftLogoX, draftLogoY)
                                    },
                                    onDragCancel = {
                                        isLogoDragging = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateLogoPos(draftLogoX, draftLogoY)
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    draftLogoX = (draftLogoX + drag.x / latestStageW).coerceIn(0.04f, 0.96f)
                                    draftLogoY = (draftLogoY + drag.y / latestStageH).coerceIn(0.04f, 0.96f)
                                }
                            }
                    ) {
                        Image(
                            bitmap = logoBitmap,
                            contentDescription = "Channel Logo Preview",
                            alpha = persistedLogo.opacity,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                // Draggable Subtitle Y Preview (NOT mirrored, <= 2 lines WYSIWYG for 16:9 & 9:16)
                if (renderConfig.subtitleEnabled) {
                    val isLandscapeStage = stageW >= stageH
                    val minStagePx = min(stageW, stageH)
                    val aspectMult = if (isLandscapeStage) 1.54f else 1.46f
                    val previewTextPx = (renderConfig.subtitleFontSizeSp * aspectMult * (minStagePx / 720f))
                        .coerceIn(with(density) { 9.5.sp.toPx() }, with(density) { 19.sp.toPx() })
                    val previewFontSp = with(density) { previewTextPx.toSp() }
                    val previewSubText = remember(sampleSubtitle, previewAspect, renderConfig.subtitleFontSizeSp) {
                        val baseText = sampleSubtitle.ifBlank {
                            "မြန်မာစာတန်း ၂ ကြောင်း နမူနာ · TTS အသံနှင့် ကိုက်ညီစွာ ထွက်ပေါ်ပါမည်။"
                        }
                        SubtitleCueSplitter.previewTwoLineSample(
                            rawText = baseText,
                            aspectRatio = previewAspect,
                            fontSizeSp = renderConfig.subtitleFontSizeSp
                        ).ifBlank { baseText }
                    }
                    val hasOutline = android.graphics.Color.alpha(renderConfig.subtitleOutlineColorHex.toInt()) > 0
                    val shadowColor = if (hasOutline) {
                        Color(renderConfig.subtitleOutlineColorHex.toInt()).copy(alpha = 0.92f)
                    } else {
                        Color(0xAA000000)
                    }
                    val safePadH = if (isLandscapeStage) 24.dp else 12.dp
                    val clampedPreviewY = draftSubY.coerceIn(0.14f, 0.88f)
                    Surface(
                        color = if (renderConfig.subtitleBoxEnabled && renderConfig.subtitleBoxOpacity > 0.02f) {
                            Color(renderConfig.subtitleBoxColorHex.toInt()).copy(alpha = renderConfig.subtitleBoxOpacity)
                        } else Color.Transparent,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset { IntOffset(0, ((clampedPreviewY - 0.5f) * stageH).roundToInt()) }
                            .padding(horizontal = safePadH)
                            .pointerInput("subtitle_drag") {
                                detectDragGestures(
                                    onDragStart = {
                                        isSubDragging = true
                                        latestOnDragActiveChanged(true)
                                    },
                                    onDragEnd = {
                                        isSubDragging = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateSubtitleY(draftSubY)
                                    },
                                    onDragCancel = {
                                        isSubDragging = false
                                        latestOnDragActiveChanged(false)
                                        latestOnUpdateSubtitleY(draftSubY)
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    draftSubY = (draftSubY + drag.y / latestStageH).coerceIn(0.14f, 0.90f)
                                }
                            }
                    ) {
                        val baseSubStyle = TextStyle(
                            fontSize = previewFontSp,
                            lineHeight = previewFontSp * 1.28f,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                            if (hasOutline) {
                                Text(
                                    text = previewSubText,
                                    color = Color(renderConfig.subtitleOutlineColorHex.toInt()),
                                    style = baseSubStyle.copy(
                                        drawStyle = Stroke(
                                            width = (previewTextPx * 0.16f).coerceIn(2.8f, 8f),
                                            join = StrokeJoin.Round,
                                            cap = StrokeCap.Round
                                        )
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = previewSubText,
                                color = Color(renderConfig.subtitleTextColorHex.toInt()),
                                style = baseSubStyle.copy(
                                    shadow = Shadow(
                                        color = shadowColor,
                                        offset = Offset(0f, 1.5f),
                                        blurRadius = if (hasOutline) 3f else 3f
                                    )
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Compact play/pause bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (exoPlayer.isPlaying) {
                        exoPlayer.pause()
                        isPlaying = false
                    } else {
                        exoPlayer.play()
                        isPlaying = true
                    }
                }
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = "Play or Pause Preview",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            val hashTag = if (antiHashMode != AntiHashFilterMode.OFF) " · Filter:${antiHashMode.id}" else ""
            Text(
                text = "${ratioMode.label} · Zoom ${String.format("%.2f", draftZoom)}x · Delogo ${draftBoxes.size}/4$hashTag",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Draws the exact StudioMax 3-layer Living Glass / Frosted Glass / Obsidian Glass frame geometry
 * right on top of the live TextureView preview so users see Layer 1 (outer crisp rim),
 * Layer 2 (frosted glass ring with rounded outer corners), and Layer 3 (inner rounded window rim).
 */
@Composable
private fun LivingGlassPreviewOverlay(
    spec: GlassFrameSpec,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val minDim = min(size.width, size.height).coerceAtLeast(1f)
        val outerInset = if (spec.outerClearEnabled) spec.outerInset * minDim else 0f
        val innerInset = spec.innerInset * minDim
        val outerR = if (spec.outerClearEnabled) spec.outerCornerRadius * minDim else 0f
        val innerR = spec.cornerRadius * minDim

        val outerRect = Rect(
            left = outerInset,
            top = outerInset,
            right = (size.width - outerInset).coerceAtLeast(outerInset + 1f),
            bottom = (size.height - outerInset).coerceAtLeast(outerInset + 1f)
        )
        val innerRect = Rect(
            left = innerInset,
            top = innerInset,
            right = (size.width - innerInset).coerceAtLeast(innerInset + 1f),
            bottom = (size.height - innerInset).coerceAtLeast(innerInset + 1f)
        )

        // Layer 2: Even-Odd rounded glass ring between outerRect and innerRect
        val ringPath = Path().apply {
            fillType = PathFillType.EvenOdd
            addRoundRect(RoundRect(outerRect, CornerRadius(outerR, outerR)))
            addRoundRect(RoundRect(innerRect, CornerRadius(innerR, innerR)))
        }
        val ringBrush = when {
            spec.darkTint >= 0.20f -> Brush.linearGradient(
                listOf(Color(0x990A0F1A), Color(0x80182234), Color(0x99080D17))
            )
            spec.frostMix >= 0.05f -> Brush.linearGradient(
                listOf(Color(0x70E2EEFF), Color(0x52B8D4F8), Color(0x70D6E6FF))
            )
            else -> Brush.linearGradient(
                listOf(Color(0x52FFFFFF), Color(0x36CBE4FF), Color(0x4ADBEAFE))
            )
        }
        drawPath(path = ringPath, brush = ringBrush)

        // Subtle outer edge refraction line separating Layer 1 (clear video) from Layer 2 (glass ring)
        if (spec.outerClearEnabled) {
            drawRoundRect(
                color = Color.White.copy(alpha = if (spec.darkTint >= 0.20f) 0.22f else 0.34f),
                topLeft = outerRect.topLeft,
                size = outerRect.size,
                cornerRadius = CornerRadius(outerR, outerR),
                style = Stroke(width = 1.dp.toPx())
            )
        }

        // Layer 3: Inner rounded window soft luminous rim
        val rimAlpha = (spec.rimStrength * 1.4f).coerceIn(0.22f, 0.72f)
        drawRoundRect(
            color = Color(0xFFF1F7FF).copy(alpha = rimAlpha),
            topLeft = innerRect.topLeft,
            size = innerRect.size,
            cornerRadius = CornerRadius(innerR, innerR),
            style = Stroke(width = 1.5.dp.toPx())
        )
    }
}

/**
 * Crisp Export Frame Guideline showing the exact output aspect ratio boundary with L-shaped corner brackets.
 */
@Composable
private fun ExportFrameGuidelineOverlay(
    showRuleOfThirds: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val strokePx = 1.25.dp.toPx()
        val cornerStrokePx = 2.5.dp.toPx()
        val arm = min(size.width, size.height).times(0.08f).coerceIn(10.dp.toPx(), 18.dp.toPx())
        val pad = strokePx

        // Outer export perimeter hairline
        drawRect(
            color = Color(0x8838BDF8),
            topLeft = Offset(pad, pad),
            size = Size(size.width - pad * 2, size.height - pad * 2),
            style = Stroke(width = strokePx)
        )

        // 4 bright L-shaped corner brackets
        val bracketColor = Color(0xEE7DD3FC)
        // Top-left
        drawLine(bracketColor, Offset(pad, pad), Offset(pad + arm, pad), cornerStrokePx, StrokeCap.Round)
        drawLine(bracketColor, Offset(pad, pad), Offset(pad, pad + arm), cornerStrokePx, StrokeCap.Round)
        // Top-right
        drawLine(bracketColor, Offset(size.width - pad, pad), Offset(size.width - pad - arm, pad), cornerStrokePx, StrokeCap.Round)
        drawLine(bracketColor, Offset(size.width - pad, pad), Offset(size.width - pad, pad + arm), cornerStrokePx, StrokeCap.Round)
        // Bottom-left
        drawLine(bracketColor, Offset(pad, size.height - pad), Offset(pad + arm, size.height - pad), cornerStrokePx, StrokeCap.Round)
        drawLine(bracketColor, Offset(pad, size.height - pad), Offset(pad, size.height - pad - arm), cornerStrokePx, StrokeCap.Round)
        // Bottom-right
        drawLine(bracketColor, Offset(size.width - pad, size.height - pad), Offset(size.width - pad - arm, size.height - pad), cornerStrokePx, StrokeCap.Round)
        drawLine(bracketColor, Offset(size.width - pad, size.height - pad), Offset(size.width - pad, size.height - pad - arm), cornerStrokePx, StrokeCap.Round)

        // Rule-of-thirds composition lines while actively panning/zooming
        if (showRuleOfThirds) {
            val gridColor = Color(0x55FFFFFF)
            val w3 = size.width / 3f
            val h3 = size.height / 3f
            drawLine(gridColor, Offset(w3, 0f), Offset(w3, size.height), 0.75.dp.toPx())
            drawLine(gridColor, Offset(w3 * 2f, 0f), Offset(w3 * 2f, size.height), 0.75.dp.toPx())
            drawLine(gridColor, Offset(0f, h3), Offset(size.width, h3), 0.75.dp.toPx())
            drawLine(gridColor, Offset(0f, h3 * 2f), Offset(size.width, h3 * 2f), 0.75.dp.toPx())
        }
    }
}
