package com.jirocap.app.ui.components

import android.net.Uri
import android.view.ViewGroup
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.ScaleFitMode
import java.io.File
import kotlin.math.roundToInt

/**
 * Interactive WYSIWYG Preview Stage:
 * - Plays source video inside exact target aspect ratio (Original, 16:9, 9:16, 1:1, 4:5)
 * - Stable-keyed 1-finger pan + 2-finger pinch zoom (never cancels mid-drag on Room updates)
 * - Up to 4 draggable + corner-resizable Delogo boxes
 * - Draggable Title + Episode banner and Subtitle Y bar
 * - Live Frame/Border indicator & Video-only Mirror preview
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
    onUpdateSubtitleY: (y: Float) -> Unit,
    sampleSubtitle: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    var isPlaying by remember { mutableStateOf(false) }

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
        onDispose { exoPlayer.release() }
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
    val previewAspect = when (ratioMode) {
        AspectRatioMode.ORIGINAL -> (srcWidth.coerceAtLeast(1).toFloat() / srcHeight.coerceAtLeast(1).toFloat()).coerceAtLeast(0.1f)
        else -> ratioMode.ratioWidth.toFloat() / ratioMode.ratioHeight.toFloat()
    }
    val boxes = remember(renderConfig.delogoBoxesJson) { renderConfig.toDelogoBoxes() }
    val titleCfg = remember(renderConfig.titleConfigJson) { renderConfig.toTitleConfig() }
    val frameStyle = FrameStyleMode.fromId(renderConfig.frameStyleId)
    val frameColor = if (frameStyle == FrameStyleMode.SOLID_BORDER || frameStyle == FrameStyleMode.ROUNDED_BORDER) {
        Color(renderConfig.frameBorderColorHex.toInt())
    } else {
        Color(frameStyle.accentHex.toInt())
    }

    // Keep latest state & callbacks without restarting pointerInput mid-drag
    val latestRenderConfig by rememberUpdatedState(renderConfig)
    val latestBoxes by rememberUpdatedState(boxes)
    val latestTitleCfg by rememberUpdatedState(titleCfg)
    val latestOnSelectBox by rememberUpdatedState(onSelectBox)
    val latestOnUpdateBoxes by rememberUpdatedState(onUpdateBoxes)
    val latestOnUpdatePanZoom by rememberUpdatedState(onUpdatePanZoom)
    val latestOnUpdateTitlePos by rememberUpdatedState(onUpdateTitlePos)
    val latestOnUpdateSubtitleY by rememberUpdatedState(onUpdateSubtitleY)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .aspectRatio(previewAspect, matchHeightConstraintsFirst = previewAspect < 1f)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(renderConfig.canvasBgColorHex.toInt()))
                .let { mod ->
                    if (frameStyle != FrameStyleMode.NONE) {
                        mod.border(
                            width = (renderConfig.frameBorderThicknessPx / 3).coerceIn(2, 10).dp,
                            color = frameColor,
                            shape = RoundedCornerShape((renderConfig.frameCornerRadiusPx / 2).coerceIn(0, 20).dp)
                        )
                    } else mod
                }
        ) {
            val stageW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
            val stageH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
            val latestStageW by rememberUpdatedState(stageW)
            val latestStageH by rememberUpdatedState(stageH)

            // Video layer with 1-finger pan + 2-finger pinch zoom + video-only mirror
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoomChange, _ ->
                            val cur = latestRenderConfig
                            val newZoom = (cur.zoom * zoomChange).coerceIn(0.6f, 3.5f)
                            val newPanX = (cur.panX + pan.x / latestStageW).coerceIn(-0.45f, 0.45f)
                            val newPanY = (cur.panY + pan.y / latestStageH).coerceIn(-0.45f, 0.45f)
                            latestOnUpdatePanZoom(newZoom, newPanX, newPanY)
                        }
                    }
                    .graphicsLayer {
                        scaleX = renderConfig.zoom * if (renderConfig.mirrorVideoOnly) -1f else 1f
                        scaleY = renderConfig.zoom
                        translationX = renderConfig.panX * stageW
                        translationY = renderConfig.panY * stageH
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = false
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                    },
                    update = { view ->
                        view.resizeMode = if (ScaleFitMode.fromId(renderConfig.scaleFitModeId) == ScaleFitMode.FILL_CROP) {
                            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        } else {
                            AspectRatioFrameLayout.RESIZE_MODE_FIT
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Draggable & Resizable Delogo Boxes (up to 4)
            boxes.forEach { box ->
                val isSelected = box.id == selectedBoxId
                val xPx = (box.x * stageW).roundToInt()
                val yPx = (box.y * stageH).roundToInt()
                val wDp = with(density) { (box.w * stageW).toDp() }
                val hDp = with(density) { (box.h * stageH).toDp() }

                Box(
                    modifier = Modifier
                        .offset { IntOffset(xPx, yPx) }
                        .size(wDp, hDp)
                        .background(
                            color = if (isSelected) Color(0x5538BDF8) else Color(0x440F172A),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .border(
                            width = if (isSelected) 2.dp else 1.dp,
                            color = if (isSelected) Color(0xFF38BDF8) else Color(0xCCF59E0B),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .pointerInput(box.id) {
                            var curX = 0f
                            var curY = 0f
                            detectDragGestures(
                                onDragStart = {
                                    latestOnSelectBox(box.id)
                                    val found = latestBoxes.firstOrNull { it.id == box.id }
                                    curX = found?.x ?: box.x
                                    curY = found?.y ?: box.y
                                }
                            ) { change, drag ->
                                change.consume()
                                curX += drag.x / latestStageW
                                curY += drag.y / latestStageH
                                val updated = latestBoxes.map { item ->
                                    if (item.id == box.id) {
                                        item.copy(x = curX, y = curY).clamped()
                                    } else item
                                }
                                latestOnUpdateBoxes(updated)
                            }
                        }
                ) {
                    Text(
                        text = box.mode.id.uppercase(),
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .background(Color(0xAA0A1020), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                    // Delete handle (top-right)
                    IconButton(
                        onClick = { latestOnUpdateBoxes(latestBoxes.filterNot { it.id == box.id }) },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(22.dp)
                            .background(Color(0xCCEF4444), CircleShape)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Remove Delogo Box", tint = Color.White, modifier = Modifier.size(13.dp))
                    }
                    // Resize corner handle (bottom-right)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(22.dp)
                            .background(Color(0xEEF59E0B), CircleShape)
                            .pointerInput("resize_${box.id}") {
                                var curW = 0f
                                var curH = 0f
                                detectDragGestures(
                                    onDragStart = {
                                        latestOnSelectBox(box.id)
                                        val found = latestBoxes.firstOrNull { it.id == box.id }
                                        curW = found?.w ?: box.w
                                        curH = found?.h ?: box.h
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    curW += drag.x / latestStageW
                                    curH += drag.y / latestStageH
                                    val updated = latestBoxes.map { item ->
                                        if (item.id == box.id) {
                                            item.copy(w = curW, h = curH).clamped()
                                        } else item
                                    }
                                    latestOnUpdateBoxes(updated)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.OpenWith, contentDescription = "Resize Delogo Box", tint = Color.Black, modifier = Modifier.size(13.dp))
                    }
                }
            }

            // Draggable Title Banner Preview (NOT mirrored)
            if (titleCfg.enabled && (titleCfg.text.isNotBlank() || titleCfg.showEpisodeTag)) {
                val combined = buildString {
                    if (titleCfg.showEpisodeTag) append(titleCfg.formatEpisodeTag())
                    if (titleCfg.showEpisodeTag && titleCfg.text.isNotBlank()) append(" · ")
                    append(titleCfg.text)
                }
                val titleOffsetY = ((titleCfg.posY - 0.5f) * stageH).roundToInt()
                val titleOffsetX = ((titleCfg.posX - 0.5f) * stageW).roundToInt()
                Surface(
                    color = Color(titleCfg.bgColorHex.toInt()).copy(alpha = titleCfg.bgOpacity),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .offset { IntOffset(titleOffsetX, titleOffsetY) }
                        .border(1.dp, Color(0x9938BDF8), RoundedCornerShape(10.dp))
                        .pointerInput("title_drag") {
                            var tx = 0.5f
                            var ty = 0.09f
                            detectDragGestures(
                                onDragStart = {
                                    tx = latestTitleCfg.posX
                                    ty = latestTitleCfg.posY
                                }
                            ) { change, drag ->
                                change.consume()
                                tx = (tx + drag.x / latestStageW).coerceIn(0.10f, 0.90f)
                                ty = (ty + drag.y / latestStageH).coerceIn(0.06f, 0.90f)
                                latestOnUpdateTitlePos(tx, ty)
                            }
                        }
                ) {
                    Text(
                        text = combined,
                        color = Color(titleCfg.textColorHex.toInt()),
                        fontSize = (titleCfg.fontSizeSp * 0.55f).coerceIn(11f, 20f).sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            // Draggable Subtitle Y Preview (NOT mirrored)
            if (renderConfig.subtitleEnabled) {
                val subOffsetY = ((renderConfig.subtitlePosY - 0.5f) * stageH).roundToInt()
                Surface(
                    color = if (renderConfig.subtitleBoxEnabled) {
                        Color(renderConfig.subtitleBoxColorHex.toInt()).copy(alpha = renderConfig.subtitleBoxOpacity)
                    } else Color.Transparent,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .offset { IntOffset(0, subOffsetY) }
                        .padding(horizontal = 14.dp)
                        .pointerInput("subtitle_drag") {
                            var sy = 0.86f
                            detectDragGestures(
                                onDragStart = { sy = latestRenderConfig.subtitlePosY }
                            ) { change, drag ->
                                change.consume()
                                sy = (sy + drag.y / latestStageH).coerceIn(0.12f, 0.92f)
                                latestOnUpdateSubtitleY(sy)
                            }
                        }
                ) {
                    Text(
                        text = sampleSubtitle.ifBlank { "မြန်မာစာတန်း နမူနာ (အပေါ်/အောက် ဆွဲရွှေ့ပါ)" },
                        color = Color(renderConfig.subtitleTextColorHex.toInt()),
                        fontSize = (renderConfig.subtitleFontSizeSp * 0.65f).coerceIn(11f, 18f).sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        // Compact play/pause bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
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
            Text(
                text = "${ratioMode.label} · Zoom ${String.format("%.2f", renderConfig.zoom)}x · Delogo ${boxes.size}/4",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
