package com.jirocap.app.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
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
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.jirocap.app.data.local.DubAudioMixMode
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.AudioPcmDsp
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
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Hardware-accelerated Media3 Transformer Render Engine for JiroCap.
 * Orchestrates Fair Use / Smart Sync / part-scoped Dubbing timeline + GPU Delogo/Crop/Frame/Title/Subtitles +
 * master -18 LUFS audio track, with homogeneous portrait encoding and lossless chunked export.
 */
@OptIn(UnstableApi::class)
object RenderEngine {

    internal const val MAX_CLIPS_PER_CHUNK = 100
    internal const val MAX_CHUNK_DURATION_MS = 600_000L // 10 minutes per chunk

    suspend fun renderProject(
        context: Context,
        project: ProjectEntity,
        segments: List<SegmentEntity>,
        renderConfig: RenderConfigEntity,
        workDir: File,
        outputMp4: File,
        partRangeMs: Pair<Long, Long>? = null,
        preferredPortraitEncoding: Boolean? = null,
        onPortraitEncodingResolved: ((Boolean) -> Unit)? = null,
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
            sourceDurationMs = project.sourceDurationMs,
            partRangeMs = partRangeMs
        )

        val isDubbing = project.mode() == WorkflowMode.DUBBING
        val attenuateVocals = isDubbing && renderConfig.dubMixModeId == DubAudioMixMode.VOCAL_ATTENUATE_DUCK.id
        val needsOrigAudio = (isDubbing && renderConfig.dubMixModeId != DubAudioMixMode.MUTE_ORIGINAL.id) ||
            (!isDubbing && renderConfig.originalAudioVolume > 0.01f)

        val origWav = if (needsOrigAudio) {
            val f = File(workDir, "orig_audio.wav")
            runCatching {
                AudioExtractor.decodeAudioToMonoWav(
                    inputFile = File(project.sourceVideoPath),
                    outputWav = f,
                    targetSampleRate = NarrationTrackBuilder.SAMPLE_RATE,
                    startMs = partRangeMs?.first ?: 0L,
                    endMs = partRangeMs?.second ?: Long.MAX_VALUE,
                    attenuateVocals = attenuateVocals
                )
            }.getOrNull()
        } else null

        val bgmWav = project.bgmAudioPath?.let(::File)?.takeIf { it.exists() }?.let { src ->
            val f = File(workDir, "bgm_audio.wav")
            runCatching {
                AudioExtractor.decodeAudioToMonoWav(src, f, NarrationTrackBuilder.SAMPLE_RATE)
            }.getOrNull()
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
        val sourceMeta = VideoOrientationUtils.probeDisplayMeta(
            videoPath = project.sourceVideoPath,
            fallbackWidth = project.sourceWidth,
            fallbackHeight = project.sourceHeight,
            fallbackDurationMs = project.sourceDurationMs
        )
        val displayW = sourceMeta.displayWidth
        val displayH = sourceMeta.displayHeight
        val isPortraitTarget = VideoOrientationUtils.isPortraitOutput(
            displaySrcW = displayW,
            displaySrcH = displayH,
            aspectRatio = renderConfig.toCropConfig().aspectRatio,
            resolution = ExportResolution.fromId(renderConfig.exportResolutionId)
        )
        DiagnosticsLogger.info(
            "Render",
            "Source: coded=${sourceMeta.rawWidth}x${sourceMeta.rawHeight} rot=${sourceMeta.rotationDegrees}° -> display=${displayW}x${displayH} (portraitTarget=$isPortraitTarget, partRange=$partRangeMs)"
        )

        val chunks = partitionClipsIntoChunks(plan.clips)
        val freezeDir = File(workDir, "freeze_frames").apply { mkdirs() }
        val retriever = if (plan.freezeCount > 0) {
            MediaMetadataRetriever().apply { setDataSource(project.sourceVideoPath) }
        } else null

        val chunkMp4s = mutableListOf<File>()
        var usePortraitEncoding = preferredPortraitEncoding ?: true
        try {
            if (chunks.size == 1) {
                fun makeSingleComposition(): Composition = buildChunkComposition(
                    context = context,
                    project = project,
                    displayW = displayW,
                    displayH = displayH,
                    renderConfig = renderConfig,
                    clips = chunks[0],
                    allSubtitleCues = plan.subtitleCues,
                    audioWav = masterWav,
                    freezeDir = freezeDir,
                    retriever = retriever,
                    chunkIndex = 0
                )
                try {
                    runTransformerComposition(
                        context = context,
                        composition = makeSingleComposition(),
                        outputFile = outputMp4,
                        portraitEncodingEnabled = usePortraitEncoding
                    ) { pct ->
                        onProgress("Rendering GPU video ($pct%)...", 30 + (pct * 68) / 100)
                    }
                } catch (e: ExportException) {
                    if (isPortraitTarget && usePortraitEncoding && VideoOrientationUtils.isEncoderCompatibilityError(e.errorCode)) {
                        DiagnosticsLogger.warn(
                            "Render",
                            "Hardware encoder rejected native portrait (${e.errorCodeName}); retrying with landscape+orientation metadata fallback"
                        )
                        runCatching { outputMp4.delete() }
                        usePortraitEncoding = false
                        onPortraitEncodingResolved?.invoke(false)
                        runTransformerComposition(
                            context = context,
                            composition = makeSingleComposition(),
                            outputFile = outputMp4,
                            portraitEncodingEnabled = false
                        ) { pct ->
                            onProgress("Rendering GPU video ($pct%)...", 30 + (pct * 68) / 100)
                        }
                    } else {
                        throw e
                    }
                }
            } else {
                DiagnosticsLogger.log("Render", "Chunked lossless export: ${chunks.size} chunks (${plan.clips.size} clips)")
                var cIdx = 0
                while (cIdx < chunks.size) {
                    val chunkClips = chunks[cIdx]
                    val chunkStartMs = chunkClips.first().outStartMs
                    val chunkEndMs = chunkClips.last().outEndMs
                    val chunkWav = File(workDir, "chunk_${cIdx}_audio.wav")
                    AudioPcmDsp.sliceWavFileMono(masterWav, chunkStartMs, chunkEndMs, chunkWav)

                    val chunkMp4 = File(workDir, "chunk_${cIdx}.mp4")
                    fun makeChunkComposition(): Composition = buildChunkComposition(
                        context = context,
                        project = project,
                        displayW = displayW,
                        displayH = displayH,
                        renderConfig = renderConfig,
                        clips = chunkClips,
                        allSubtitleCues = plan.subtitleCues,
                        audioWav = chunkWav,
                        freezeDir = freezeDir,
                        retriever = retriever,
                        chunkIndex = cIdx
                    )
                    try {
                        runTransformerComposition(
                            context = context,
                            composition = makeChunkComposition(),
                            outputFile = chunkMp4,
                            portraitEncodingEnabled = usePortraitEncoding
                        ) { pct ->
                            val overall = 30 + (((cIdx * 100 + pct) * 62) / (chunks.size * 100))
                            onProgress("Rendering chunk ${cIdx + 1}/${chunks.size} ($pct%)...", overall)
                        }
                        chunkMp4s += chunkMp4
                        runCatching { chunkWav.delete() }
                        cIdx++
                    } catch (e: ExportException) {
                        runCatching { chunkWav.delete() }
                        if (isPortraitTarget && usePortraitEncoding && VideoOrientationUtils.isEncoderCompatibilityError(e.errorCode)) {
                            DiagnosticsLogger.warn(
                                "Render",
                                "Hardware encoder rejected native portrait on chunk ${cIdx + 1} (${e.errorCodeName}); restarting all chunks uniformly with metadata rotation fallback"
                            )
                            runCatching { chunkMp4.delete() }
                            chunkMp4s.forEach { runCatching { it.delete() } }
                            chunkMp4s.clear()
                            usePortraitEncoding = false
                            onPortraitEncodingResolved?.invoke(false)
                            cIdx = 0
                        } else {
                            throw e
                        }
                    }
                }
                onProgress("Merging MP4 chunks losslessly...", 94)
                Mp4LosslessMerger.mergeChunks(chunkMp4s, outputMp4)
            }
            onPortraitEncodingResolved?.invoke(usePortraitEncoding)
        } finally {
            runCatching { retriever?.release() }
            chunkMp4s.forEach { runCatching { it.delete() } }
        }

        val outMeta = VideoOrientationUtils.probeDisplayMeta(outputMp4.absolutePath)
        DiagnosticsLogger.success(
            "Render",
            "Exported ${outputMp4.name} (${outputMp4.length() / 1024} KB · coded=${outMeta.rawWidth}x${outMeta.rawHeight}, rot=${outMeta.rotationDegrees}°, display=${outMeta.displayWidth}x${outMeta.displayHeight})"
        )
        onProgress("Render Complete", 100)
        outputMp4
    }

    internal fun partitionClipsIntoChunks(clips: List<PlannedVideoClip>): List<List<PlannedVideoClip>> {
        if (clips.isEmpty()) return emptyList()
        // Split any single oversized MOVE clip (> MAX_CHUNK_DURATION_MS) so full-movie renders chunk cleanly
        val normalized = mutableListOf<PlannedVideoClip>()
        for (clip in clips) {
            val outDur = (clip.outEndMs - clip.outStartMs).coerceAtLeast(1L)
            if (clip.kind == PlannedClipKind.MOVE && outDur > MAX_CHUNK_DURATION_MS) {
                val srcDur = (clip.srcEndMs - clip.srcStartMs).coerceAtLeast(1L)
                var curOut = clip.outStartMs
                while (curOut < clip.outEndMs) {
                    val nextOut = min(clip.outEndMs, curOut + MAX_CHUNK_DURATION_MS)
                    val fracStart = (curOut - clip.outStartMs).toDouble() / outDur.toDouble()
                    val fracEnd = (nextOut - clip.outStartMs).toDouble() / outDur.toDouble()
                    val subSrcStart = clip.srcStartMs + (srcDur * fracStart).roundToLong()
                    val subSrcEnd = if (nextOut >= clip.outEndMs) {
                        clip.srcEndMs
                    } else {
                        (clip.srcStartMs + (srcDur * fracEnd).roundToLong()).coerceIn(subSrcStart + 100L, clip.srcEndMs)
                    }
                    normalized += clip.copy(
                        srcStartMs = subSrcStart,
                        srcEndMs = subSrcEnd,
                        outStartMs = curOut,
                        outEndMs = nextOut
                    )
                    curOut = nextOut
                }
            } else {
                normalized += clip
            }
        }

        val result = mutableListOf<List<PlannedVideoClip>>()
        var current = mutableListOf<PlannedVideoClip>()
        var chunkStartMs = normalized.first().outStartMs

        for (clip in normalized) {
            val wouldExceedDur = current.isNotEmpty() && (clip.outEndMs - chunkStartMs > MAX_CHUNK_DURATION_MS)
            val wouldExceedCount = current.size >= MAX_CLIPS_PER_CHUNK
            if (wouldExceedDur || wouldExceedCount) {
                result += current
                current = mutableListOf()
                chunkStartMs = clip.outStartMs
            }
            current += clip
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    private fun buildChunkComposition(
        context: Context,
        project: ProjectEntity,
        displayW: Int,
        displayH: Int,
        renderConfig: RenderConfigEntity,
        clips: List<PlannedVideoClip>,
        allSubtitleCues: List<TimedSubtitleCue>,
        audioWav: File,
        freezeDir: File,
        retriever: MediaMetadataRetriever?,
        chunkIndex: Int
    ): Composition {
        val chunkStartUs = clips.first().outStartMs * 1_000L
        val chunkEndUs = clips.last().outEndMs * 1_000L
        val videoItems = mutableListOf<EditedMediaItem>()

        clips.forEachIndexed { idx, clip ->
            val clipDurMs = (clip.outEndMs - clip.outStartMs).coerceAtLeast(100L)
            val clipDurUs = clipDurMs * 1_000L
            val baseEffects = RenderEffectBuilder.buildClipVideoEffects(
                renderConfig = renderConfig,
                srcW = displayW,
                srcH = displayH,
                freezeZoomStart = clip.freezeZoomStart,
                freezeZoomEnd = clip.freezeZoomEnd,
                clipDurationUs = clipDurUs
            ).toMutableList()

            if (clip.kind == PlannedClipKind.FREEZE_ZOOM) {
                val imgFile = File(freezeDir, "fz_${chunkIndex}_$idx.jpg")
                val extracted = retriever?.let { r ->
                    r.getFrameAtTime(clip.srcStartMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: r.getFrameAtTime(clip.srcStartMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                }
                val bmp = extracted ?: Bitmap.createBitmap(
                    displayW.coerceIn(128, 1920),
                    displayH.coerceIn(128, 1920),
                    Bitmap.Config.ARGB_8888
                ).also { Canvas(it).drawColor(renderConfig.canvasBgColorHex.toInt()) }

                FileOutputStream(imgFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                bmp.recycle()
                val mediaItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(imgFile))
                    .setImageDurationMs(clipDurMs)
                    .build()
                videoItems += EditedMediaItem.Builder(mediaItem)
                    .setRemoveAudio(true)
                    .setFrameRate(renderConfig.exportFps.coerceIn(24, 30))
                    .setEffects(Effects(emptyList(), baseEffects))
                    .build()
            } else {
                if (kotlin.math.abs(clip.videoSpeed - 1.0f) > 0.005f) {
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

        // Shift subtitle cues to chunk-local composition timeline (0..chunkDurUs) so global PTS matches across ALL clips
        val compositionSubCues = allSubtitleCues
            .filter { it.endUs >= chunkStartUs && it.startUs <= chunkEndUs }
            .map { cue ->
                TimedSubtitleCue(
                    startUs = (cue.startUs - chunkStartUs).coerceAtLeast(0L),
                    endUs = (cue.endUs - chunkStartUs).coerceAtLeast(10_000L),
                    text = cue.text
                )
            }
        val compositionOverlays = RenderEffectBuilder.buildCompositionOverlays(
            context = context,
            renderConfig = renderConfig,
            compositionSubtitleCues = compositionSubCues
        )

        val audioItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(audioWav)))
            .setRemoveVideo(true)
            .build()

        return Composition.Builder(
            listOf(
                EditedMediaItemSequence(videoItems),
                EditedMediaItemSequence(listOf(audioItem))
            )
        )
            .setEffects(Effects(emptyList(), compositionOverlays))
            .build()
    }

    private suspend fun runTransformerComposition(
        context: Context,
        composition: Composition,
        outputFile: File,
        portraitEncodingEnabled: Boolean = true,
        onPercent: (Int) -> Unit
    ) {
        val done = CompletableDeferred<Unit>()
        val mainHandler = Handler(Looper.getMainLooper())
        var transformerRef: Transformer? = null

        withContext(Dispatchers.Main) {
            val encoderFactory = DefaultEncoderFactory.Builder(context.applicationContext)
                .setEnableFallback(true)
                .build()
            val transformer = Transformer.Builder(context)
                .setEncoderFactory(encoderFactory)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setPortraitEncodingEnabled(portraitEncodingEnabled)
                .setMaxDelayBetweenMuxerSamplesMs(C.TIME_UNSET)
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
            if (!done.isCompleted) {
                mainHandler.post { runCatching { transformerRef?.cancel() } }
            }
        }
    }

    private fun constantSpeedProvider(speed: Float): SpeedProvider = object : SpeedProvider {
        override fun getSpeed(timeUs: Long): Float = speed
        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
    }
}
