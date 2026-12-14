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
import androidx.compose.runtime.mutableFloatStateOf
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
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Interactive WYSIWYG Preview Stage (120fps local-draft gesture architecture):
 * - All drag/resize/pan/zoom gestures update local Compose state ONLY during active touch
 *   (zero per-frame Room SQLite writes or recomposition jitter) and commit cleanly on release.
 * - Parent verticalScroll is automatically paused while dragging any box, title, or subtitle.
 * - 44dp corner touch targets on Delogo box resize & delete handles for effortless thumb control.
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
    onDragActiveChanged: (Boolean) -> Unit = {},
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
    val persistedBoxes = remember(renderConfig.delogoBoxesJson) { renderConfig.toDelogoBoxes() }
    val persistedTitle = remember(renderConfig.titleConfigJson) { renderConfig.toTitleConfig() }
    val frameStyle = FrameStyleMode.fromId(renderConfig.frameStyleId)
    val frameColor = if (frameStyle == FrameStyleMode.SOLID_BORDER || frameStyle == FrameStyleMode.ROUNDED_BORDER) {
        Color(renderConfig.frameBorderColorHex.toInt())
    } else {
        Color(frameStyle.accentHex.toInt())
    }

    // Local 120fps draft states — never fight Room emissions mid-drag!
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
    // Debounced commit for pinch/pan transforms so Room is written once gesture pauses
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
    val latestOnUpdateSubtitleY by rememberUpdatedState(onUpdateSubtitleY)
    val latestOnDragActiveChanged by rememberUpdatedState(onDragActiveChanged)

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
                            if (abs(zoomChange - 1f) > 0.001f || abs(pan.x) > 0.2f || abs(pan.y) > 0.2f) {
                                isPanZoomDirty = true
                                draftZoom = (draftZoom * zoomChange).coerceIn(0.6f, 3.5f)
                                draftPanX = (draftPanX + pan.x / latestStageW).coerceIn(-0.45f, 0.45f)
                                draftPanY = (draftPanY + pan.y / latestStageH).coerceIn(-0.45f, 0.45f)
                            }
                        }
                    }
                    .graphicsLayer {
                        scaleX = draftZoom * if (renderConfig.mirrorVideoOnly) -1f else 1f
                        scaleY = draftZoom
                        translationX = draftPanX * stageW
                        translationY = draftPanY * stageH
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

            // Draggable & Resizable Delogo Boxes (up to 4) — pure 120fps local state during drag!
            draftBoxes.forEach { box ->
                val isSelected = box.id == selectedBoxId
                val xPx = (box.x * stageW).roundToInt()
                val yPx = (box.y * stageH).roundToInt()
                val wDp = with(density) { (box.w * stageW).toDp() }.coerceAtLeast(76.dp)
                val hDp = with(density) { (box.h * stageH).toDp() }.coerceAtLeast(52.dp)

                Box(
                    modifier = Modifier
                        .offset { IntOffset(xPx, yPx) }
                        .size(wDp, hDp)
                        .background(
                            color = if (isSelected) Color(0x5538BDF8) else Color(0x440F172A),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .border(
                            width = if (isSelected) 2.5.dp else 1.5.dp,
                            color = if (isSelected) Color(0xFF38BDF8) else Color(0xEEF59E0B),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .pointerInput(box.id) {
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
                ) {
                    Text(
                        text = box.mode.id.uppercase(),
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .background(Color(0xBB0A1020), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                    // Delete handle inside box bounds (top-right)
                    IconButton(
                        onClick = {
                            val next = draftBoxes.filterNot { it.id == box.id }
                            draftBoxes = next
                            latestOnUpdateBoxes(next)
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(34.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .background(Color(0xEEEF4444), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Remove Delogo Box", tint = Color.White, modifier = Modifier.size(13.dp))
                        }
                    }
                    // Resize corner handle inside box bounds (bottom-right, 44dp touch zone)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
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
                                                w = curW.coerceIn(0.06f, (1f - item.x).coerceAtLeast(0.06f)),
                                                h = curH.coerceIn(0.05f, (1f - item.y).coerceAtLeast(0.05f))
                                            ).clamped()
                                        } else item
                                    }
                                }
                            },
                        contentAlignment = Alignment.BottomEnd
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .background(Color(0xFFF59E0B), CircleShape)
                                .border(1.5.dp, Color(0xFF0A1020), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.OpenWith, contentDescription = "Resize Delogo Box", tint = Color.Black, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            // Draggable Title Banner Preview (NOT mirrored, 120fps local state)
            if (persistedTitle.enabled && (persistedTitle.text.isNotBlank() || persistedTitle.showEpisodeTag)) {
                val combined = buildString {
                    if (persistedTitle.showEpisodeTag) append(persistedTitle.formatEpisodeTag())
                    if (persistedTitle.showEpisodeTag && persistedTitle.text.isNotBlank()) append(" · ")
                    append(persistedTitle.text)
                }
                Surface(
                    color = Color(persistedTitle.bgColorHex.toInt()).copy(alpha = persistedTitle.bgOpacity),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .offset {
                            IntOffset(
                                ((draftTitleX - 0.5f) * stageW).roundToInt(),
                                ((draftTitleY - 0.5f) * stageH).roundToInt()
                            )
                        }
                        .border(1.dp, Color(0x9938BDF8), RoundedCornerShape(10.dp))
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
                                draftTitleX = (draftTitleX + drag.x / latestStageW).coerceIn(0.10f, 0.90f)
                                draftTitleY = (draftTitleY + drag.y / latestStageH).coerceIn(0.06f, 0.90f)
                            }
                        }
                ) {
                    Text(
                        text = combined,
                        color = Color(persistedTitle.textColorHex.toInt()),
                        fontSize = (persistedTitle.fontSizeSp * 0.55f).coerceIn(11f, 20f).sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            // Draggable Subtitle Y Preview (NOT mirrored, 120fps local state)
            if (renderConfig.subtitleEnabled) {
                Surface(
                    color = if (renderConfig.subtitleBoxEnabled) {
                        Color(renderConfig.subtitleBoxColorHex.toInt()).copy(alpha = renderConfig.subtitleBoxOpacity)
                    } else Color.Transparent,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .offset { IntOffset(0, ((draftSubY - 0.5f) * stageH).roundToInt()) }
                        .padding(horizontal = 14.dp)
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
                                draftSubY = (draftSubY + drag.y / latestStageH).coerceIn(0.12f, 0.92f)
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
                text = "${ratioMode.label} · Zoom ${String.format("%.2f", draftZoom)}x · Delogo ${draftBoxes.size}/4",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
