package com.jirocap.app.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.NarrationTrackBuilder
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Hardware-accelerated Media3 Transformer Render Engine for JiroCap.
 * Orchestrates Fair Use / Smart Sync / Dubbing timeline + GPU Delogo/Crop/Frame/Title/Subtitles +
 * master -18 LUFS audio track.
 */
@OptIn(UnstableApi::class)
object RenderEngine {

    suspend fun renderProject(
        context: Context,
        project: ProjectEntity,
        segments: List<SegmentEntity>,
        renderConfig: RenderConfigEntity,
        workDir: File,
        outputMp4: File,
        onProgress: (String, Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        workDir.mkdirs()
        outputMp4.parentFile?.mkdirs()

        val freezeSpots = if (renderConfig.autoFreezeEnabled) {
            onProgress("Detecting still spots (freezedetect)...", 5)
            FreezeSpotDetector.detectStillTimestampsMs(project.sourceVideoPath, project.sourceDurationMs)
        } else {
            emptyList()
        }

        onProgress("Planning Fair Use & Smart Sync timeline...", 12)
        val plan = FairUseTimelinePlanner.buildPlan(
            mode = project.mode(),
            segments = segments,
            fairUse = renderConfig.toFairUseConfig(),
            freezeSpotsMs = freezeSpots,
            sourceDurationMs = project.sourceDurationMs
        )

        // Extract optional original & BGM wavs for master audio mix
        val origWav = if (renderConfig.originalAudioVolume > 0.01f || project.mode().id == "dubbing") {
            val f = File(workDir, "orig_audio.wav")
            runCatching { AudioExtractor.decodeAudioToMonoWav(File(project.sourceVideoPath), f, 24_000) }.getOrNull()
        } else null
        val bgmWav = project.bgmAudioPath?.let(::File)?.takeIf { it.exists() }?.let { src ->
            val f = File(workDir, "bgm_audio.wav")
            runCatching { AudioExtractor.decodeAudioToMonoWav(src, f, 24_000) }.getOrNull()
        }

        onProgress("Mixing master audio (-18 LUFS)...", 20)
        val masterWav = NarrationTrackBuilder.buildMasterTrack(
            mode = project.mode(),
            placements = plan.audioCues,
            totalDurationMs = plan.totalOutputDurationMs,
            renderConfig = renderConfig,
            bgmWavFile = bgmWav,
            originalWavFile = origWav,
            outputWav = File(workDir, "master_audio.wav")
        )

        onProgress("Building GPU video pipeline...", 28)
        val videoItems = mutableListOf<EditedMediaItem>()
        val freezeDir = File(workDir, "freeze_frames").apply { mkdirs() }
        val retriever = if (plan.freezeCount > 0) MediaMetadataRetriever().apply { setDataSource(project.sourceVideoPath) } else null

        try {
            plan.clips.forEachIndexed { idx, clip ->
                val clipDurUs = (clip.outEndMs - clip.outStartMs).coerceAtLeast(100L) * 1_000L
                val relCues = plan.subtitleCues
                    .filter { it.endUs >= clip.outStartMs * 1_000L && it.startUs <= clip.outEndMs * 1_000L }
                    .map { cue ->
                        TimedSubtitleCue(
                            startUs = (cue.startUs - clip.outStartMs * 1_000L).coerceAtLeast(0L),
                            endUs = (cue.endUs - clip.outStartMs * 1_000L).coerceAtLeast(10_000L),
                            text = cue.text
                        )
                    }
                val baseEffects = RenderEffectBuilder.buildClipVideoEffects(
                    context = context,
                    renderConfig = renderConfig,
                    srcW = project.sourceWidth,
                    srcH = project.sourceHeight,
                    subtitleCues = relCues,
                    freezeZoomStart = clip.freezeZoomStart,
                    freezeZoomEnd = clip.freezeZoomEnd,
                    clipDurationUs = clipDurUs
                ).toMutableList()

                if (clip.kind == PlannedClipKind.FREEZE_ZOOM && retriever != null) {
                    val bmp = retriever.getFrameAtTime(clip.srcStartMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    val imgFile = File(freezeDir, "fz_$idx.jpg")
                    if (bmp != null) {
                        FileOutputStream(imgFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                        bmp.recycle()
                        val mediaItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(imgFile))
                            .setImageDurationMs((clip.outEndMs - clip.outStartMs).coerceAtLeast(200L))
                            .build()
                        videoItems += EditedMediaItem.Builder(mediaItem)
                            .setRemoveAudio(true)
                            .setFrameRate(renderConfig.exportFps.coerceIn(24, 30))
                            .setEffects(Effects(emptyList(), baseEffects))
                            .build()
                    }
                } else {
                    if (kotlin.math.abs(clip.videoSpeed - 1.0f) > 0.02f) {
                        baseEffects.add(0, SpeedChangeEffect(constantSpeedProvider(clip.videoSpeed)))
                    }
                    val mediaItem = MediaItem.Builder()
                        .setUri(Uri.fromFile(File(project.sourceVideoPath)))
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(clip.srcStartMs)
                                .setEndPositionMs(clip.srcEndMs)
                                .build()
                        )
                        .build()
                    videoItems += EditedMediaItem.Builder(mediaItem)
                        .setRemoveAudio(true)
                        .setEffects(Effects(emptyList(), baseEffects))
                        .build()
                }
            }
        } finally {
            runCatching { retriever?.release() }
        }

        val audioItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(masterWav)))
            .setRemoveVideo(true)
            .build()

        val composition = Composition.Builder(
            listOf(
                EditedMediaItemSequence(videoItems),
                EditedMediaItemSequence(listOf(audioItem))
            )
        ).build()

        runTransformerComposition(context, composition, outputMp4) { pct ->
            onProgress("Rendering GPU video ($pct%)...", 30 + (pct * 68) / 100)
        }

        DiagnosticsLogger.success("Render", "Exported ${outputMp4.name} (${outputMp4.length() / 1024} KB)")
        onProgress("Render Complete", 100)
        outputMp4
    }

    private suspend fun runTransformerComposition(
        context: Context,
        composition: Composition,
        outputFile: File,
        onPercent: (Int) -> Unit
    ) {
        val done = CompletableDeferred<Unit>()
        val mainHandler = Handler(Looper.getMainLooper())
        var transformerRef: Transformer? = null

        withContext(Dispatchers.Main) {
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (!done.isCompleted) done.complete(Unit)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (!done.isCompleted) done.completeExceptionally(exportException)
                    }
                })
                .build()
            transformerRef = transformer
            transformer.start(composition, outputFile.absolutePath)
        }

        val pollJob = kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch {
            val holder = ProgressHolder()
            while (isActive && !done.isCompleted) {
                val state = transformerRef?.getProgress(holder) ?: Transformer.PROGRESS_STATE_NOT_STARTED
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onPercent(holder.progress.coerceIn(0, 100))
                }
                delay(300L)
            }
        }
        try {
            done.await()
        } finally {
            pollJob.cancel()
            mainHandler.post { runCatching { transformerRef?.cancel() } }
        }
    }

    private fun constantSpeedProvider(speed: Float): SpeedProvider = object : SpeedProvider {
        override fun getSpeed(timeUs: Long): Float = speed
        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
    }
}
