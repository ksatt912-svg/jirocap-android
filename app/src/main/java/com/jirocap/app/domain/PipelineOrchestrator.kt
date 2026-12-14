package com.jirocap.app.domain

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.JiroCapDatabase
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.data.settings.SettingsStore
import com.jirocap.app.engine.ai.BurmeseGrammarAuditor
import com.jirocap.app.engine.ai.DubbingStudioEngine
import com.jirocap.app.engine.ai.LlmPromptBuilder
import com.jirocap.app.engine.ai.LlmTranslationEngine
import com.jirocap.app.engine.ai.OcrScriptLanguage
import com.jirocap.app.engine.ai.OriginalRecapEngine
import com.jirocap.app.engine.ai.StoryMemoryBridge
import com.jirocap.app.engine.ai.TranscriptionEngine
import com.jirocap.app.engine.ai.VideoOcrEngine
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.OwnVoiceSmartSplitter
import com.jirocap.app.engine.tts.TtsOrchestrator
import com.jirocap.app.engine.video.GalleryExportHelper
import com.jirocap.app.engine.video.RenderEngine
import com.jirocap.app.service.RenderForegroundService
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

data class PipelineProgress(
    val isRunning: Boolean = false,
    val stepIndex: Int = 0,
    val message: String = "",
    val percent: Int = 0,
    val error: String? = null
)

class PipelineOrchestrator(
    private val context: Context,
    private val db: JiroCapDatabase,
    private val settingsStore: SettingsStore
) {
    private val gson = Gson()
    private val castListType = object : TypeToken<List<CastCharacter>>() {}.type
    private val _progress = MutableStateFlow(PipelineProgress())
    val progress: StateFlow<PipelineProgress> = _progress.asStateFlow()

    private var lastLoggedMsg: String = ""

    private fun report(step: Int, msg: String, pct: Int) {
        _progress.value = PipelineProgress(true, step, msg, pct, null)
        RenderForegroundService.updateProgress(context, msg, pct)
        if (msg != lastLoggedMsg) {
            lastLoggedMsg = msg
            DiagnosticsLogger.info("Step $step", "$msg ($pct%)")
        }
    }

    private fun finish(step: Int, msg: String) {
        _progress.value = PipelineProgress(false, step, msg, 100, null)
        DiagnosticsLogger.success("Step $step", msg)
        lastLoggedMsg = ""
        RenderForegroundService.stop(context)
    }

    private fun fail(step: Int, err: Throwable) {
        DiagnosticsLogger.error("Pipeline", err.message ?: "Pipeline failed", err)
        lastLoggedMsg = ""
        _progress.value = PipelineProgress(false, step, err.message ?: "Error", 0, err.message)
        RenderForegroundService.stop(context)
    }

    fun markCancelled(reason: String = "Stopped by user (completed lines saved; tap again to resume)") {
        TaskPauseController.resume()
        DiagnosticsLogger.warn("Pipeline", reason)
        lastLoggedMsg = ""
        _progress.value = PipelineProgress(false, _progress.value.stepIndex, reason, 0, null)
        RenderForegroundService.stop(context)
    }

    fun clearError() {
        val cur = _progress.value
        if (!cur.isRunning && cur.error != null) {
            _progress.value = cur.copy(error = null)
        }
    }

    private fun projectDir(projectId: String): File =
        File(context.filesDir, "projects/$projectId").apply { mkdirs() }

    private fun computeStage1CacheHash(project: ProjectEntity, partIndex: Int? = null): String =
        "${project.sourceVideoPath}|${project.sourceDurationMs}|part=${partIndex ?: "full"}|stage1_v3"

    suspend fun runExtractAudioOrOcr(
        projectId: String,
        useOcr: Boolean,
        ocrLang: OcrScriptLanguage = OcrScriptLanguage.CHINESE,
        partIndex: Int? = null
    ) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val settings = settingsStore.getSnapshot()
            val dir = projectDir(projectId)
            val (rangeStartMs, rangeEndMs) = StoryMemoryBridge.computePartRangeMs(project.sourceDurationMs, partIndex)
            val partTag = if (partIndex != null) " (${StoryMemoryBridge.formatPartLabel(project.sourceDurationMs, partIndex)})" else ""
            val segments = if (useOcr) {
                report(1, "Reading hardcoded subtitles$partTag (ML Kit OCR)...", 10)
                VideoOcrEngine.extractHardcodedSubtitles(
                    videoPath = project.sourceVideoPath,
                    projectId = projectId,
                    durationMs = project.sourceDurationMs,
                    language = ocrLang
                ) { pct -> report(1, "OCR scanning frames$partTag ($pct%)...", pct) }
                    .filter { partIndex == null || (it.startMs in rangeStartMs..rangeEndMs) }
            } else {
                report(1, "Extracting audio$partTag for transcription...", 15)
                val wav = File(dir, "source_speech.wav")
                AudioExtractor.decodeAudioToMonoWav(
                    inputFile = File(project.sourceVideoPath),
                    outputWav = wav,
                    targetSampleRate = 16_000,
                    startMs = rangeStartMs,
                    endMs = rangeEndMs
                )
                report(1, "Transcribing speech$partTag (Whisper/Gemini)...", 55)
                TranscriptionEngine.transcribeAudioFile(wav, projectId, settings, offsetMs = rangeStartMs)
            }
            db.segmentDao().deleteByProject(projectId)
            db.segmentDao().upsertAll(segments)
            db.projectDao().update(
                project.copy(
                    stage1CacheHash = "",
                    currentStep = 2,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            finish(2, "Extracted ${segments.size} lines$partTag")
        } catch (ce: CancellationException) {
            markCancelled()
            throw ce
        } catch (t: Throwable) {
            fail(1, t)
        }
    }

    suspend fun importSrt(projectId: String, srtText: String) = withContext(Dispatchers.IO) {
        val project = db.projectDao().getById(projectId) ?: return@withContext
        val parsed = TranscriptionEngine.parseSrt(srtText, projectId)
        db.segmentDao().deleteByProject(projectId)
        db.segmentDao().upsertAll(parsed)
        db.projectDao().update(
            project.copy(
                stage1CacheHash = "",
                currentStep = 2,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        DiagnosticsLogger.success("SRT", "Imported ${parsed.size} subtitle lines")
    }

    suspend fun runScriptGeneration(
        projectId: String,
        forceReanalyzeVideo: Boolean = false,
        partIndex: Int? = null
    ) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val settings = settingsStore.getSnapshot()
            val existingSegments = db.segmentDao().getByProject(projectId)
            val renderCfg = db.renderConfigDao().getByProject(projectId) ?: RenderConfigEntity(projectId)
            val config = project.toScriptWritingConfig()

            when (project.mode()) {
                WorkflowMode.ORIGINAL_RECAP -> {
                    val expectedHash = computeStage1CacheHash(project, partIndex)
                    val cacheValid = !forceReanalyzeVideo &&
                        project.stage1CacheHash == expectedHash &&
                        existingSegments.any { it.beatId.isNotBlank() }
                    val cachedBeats = if (cacheValid) existingSegments else emptyList()
                    val existingCast = StoryMemoryBridge.parseCast(project.castRegistryJson)
                    val cachedCast = if (cacheValid) existingCast else emptyList()

                    // When starting a fresh part (or with linked memory), carry over prior cast, ledger, and narration tail!
                    val priorCast = if (!cacheValid) existingCast else emptyList()
                    val priorLedger = if (!cacheValid) StoryMemoryBridge.parseLedger(project.continuityLedgerJson) else emptyList()
                    val priorTail = if (!cacheValid) {
                        val savedTail = StoryMemoryBridge.readPriorTailText(project.contextMemoryJson)
                        val prevPartSegmentsTail = existingSegments
                            .filter { !it.isSkipped && it.burmeseText.isNotBlank() }
                            .takeLast(2)
                            .joinToString(" ") { it.burmeseText.trim() }
                        prevPartSegmentsTail.ifBlank { savedTail }
                    } else ""

                    val (rangeStartMs, rangeEndMs) = StoryMemoryBridge.computePartRangeMs(project.sourceDurationMs, partIndex)
                    val partLabel = StoryMemoryBridge.formatPartLabel(project.sourceDurationMs, partIndex)
                    if (priorCast.isNotEmpty() || priorLedger.isNotEmpty()) {
                        DiagnosticsLogger.info(
                            "Memory",
                            "Carrying story continuity into $partLabel (cast=${priorCast.size}, ledger=${priorLedger.size})"
                        )
                    }

                    val (finalBeats, cast, ledger) = OriginalRecapEngine.runFull4StagePipeline(
                        projectId = projectId,
                        videoPath = project.sourceVideoPath,
                        durationMs = project.sourceDurationMs,
                        config = config,
                        settings = settings,
                        cachedStage1Beats = cachedBeats,
                        cachedCast = cachedCast,
                        priorCast = priorCast,
                        priorLedger = priorLedger,
                        priorTailText = priorTail,
                        rangeStartMs = rangeStartMs,
                        rangeEndMs = rangeEndMs,
                        workDir = File(projectDir(projectId), "stage1_tmp")
                    ) { msg, pct -> report(2, msg, pct) }

                    val newTail = finalBeats
                        .filter { !it.isSkipped && it.burmeseText.isNotBlank() }
                        .takeLast(2)
                        .joinToString(" ") { it.burmeseText.trim() }
                    val updatedCtx = StoryMemoryBridge.withTailSaved(
                        contextMemoryJson = project.contextMemoryJson,
                        tailText = newTail,
                        sourceTitle = project.title,
                        partLabel = partLabel
                    )

                    db.segmentDao().deleteByProject(projectId)
                    db.segmentDao().upsertAll(finalBeats)
                    db.projectDao().update(
                        project.copy(
                            castRegistryJson = gson.toJson(cast),
                            continuityLedgerJson = gson.toJson(ledger.takeLast(8)),
                            contextMemoryJson = updatedCtx,
                            stage1CacheHash = expectedHash,
                            currentStep = 3,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    )
                    val activeCount = finalBeats.count { !it.isSkipped }
                    finish(3, "Original Recap ready [$partLabel] ($activeCount/${finalBeats.size} active beats)")
                }

                WorkflowMode.DUBBING -> {
                    require(existingSegments.isNotEmpty()) { "Transcribe သို့ SRT အရင်ထည့်ပါ။" }
                    report(2, "Analyzing speakers & voice timbre...", 20)
                    val audioFile = File(projectDir(projectId), "source_speech.wav").takeIf { it.exists() }
                    val (cast, diarizedMap) = DubbingStudioEngine.diarizeWithAudio(existingSegments, audioFile, settings)
                    val tagged = existingSegments.map { seg ->
                        val d = diarizedMap[seg.orderIndex]
                        if (d != null) seg.copy(speakerId = d.speakerLabel, speakerGender = d.gender) else seg
                    }

                    val translated = tagged.toMutableList()
                    val batches = tagged.chunked(20)
                    for ((bIdx, batch) in batches.withIndex()) {
                        report(2, "Translating dubbing dialogue ${bIdx + 1}/${batches.size}...", 35 + (bIdx * 50) / batches.size)
                        val prompt = LlmPromptBuilder.buildDubbingTranslationPrompt(batch, cast, project.dubOutputLanguage)
                        val raw = LlmTranslationEngine.generateText(prompt, settings)
                        val map = LlmTranslationEngine.parseIdTextItemsJson(raw)
                        val flaggedForRepair = mutableListOf<Pair<com.jirocap.app.data.local.SegmentEntity, List<String>>>()

                        batch.forEach { seg ->
                            val txt = map[seg.orderIndex].orEmpty()
                            val idx = translated.indexOfFirst { it.id == seg.id }
                            if (idx >= 0 && txt.isNotBlank()) {
                                val updatedSeg = translated[idx].copy(burmeseText = txt, status = SegmentStatus.TRANSLATED.name)
                                translated[idx] = updatedSeg
                                val pronounWarnings = BurmeseGrammarAuditor.auditDubbingPronouns(txt, seg.speakerGender)
                                if (pronounWarnings.isNotEmpty()) {
                                    flaggedForRepair += updatedSeg to pronounWarnings
                                }
                            }
                        }

                        // Targeted pronoun repair pass if any gender/pronoun leak was detected
                        if (flaggedForRepair.isNotEmpty()) {
                            runCatching {
                                val repairPrompt = DubbingStudioEngine.buildDubbingPronounRepairPrompt(
                                    flaggedForRepair,
                                    project.dubOutputLanguage
                                )
                                val repairedMap = LlmTranslationEngine.parseIdTextItemsJson(
                                    LlmTranslationEngine.generateText(repairPrompt, settings)
                                )
                                flaggedForRepair.forEach { (seg, oldIssues) ->
                                    val repaired = repairedMap[seg.orderIndex]?.trim().orEmpty()
                                    if (repaired.isNotBlank()) {
                                        val newIssues = BurmeseGrammarAuditor.auditDubbingPronouns(repaired, seg.speakerGender)
                                        if (newIssues.size < oldIssues.size) {
                                            val idx = translated.indexOfFirst { it.id == seg.id }
                                            if (idx >= 0) translated[idx] = translated[idx].copy(burmeseText = repaired)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val allVoices = db.voiceProfileDao().getAll().ifEmpty { TtsOrchestrator.defaultVoiceCatalog() }
                    val engineVoices = allVoices.filter { it.engineId == renderCfg.ttsEngineId }.ifEmpty { allVoices }
                    val engineFallback = engineVoices.firstOrNull { it.voiceCode == project.dubUnsureVoiceId }?.voiceCode
                        ?: engineVoices.firstOrNull { it.voiceCode == renderCfg.ttsVoiceId }?.voiceCode
                        ?: engineVoices.firstOrNull()?.voiceCode
                        ?: renderCfg.ttsVoiceId

                    val mapped = DubbingStudioEngine.assignCastVoices(
                        segments = translated,
                        cast = cast,
                        availableVoices = engineVoices,
                        unsureFallbackVoiceId = engineFallback,
                        splitVoices = project.dubSplitVoices,
                        singleVoiceId = renderCfg.ttsVoiceId.ifBlank { engineFallback }
                    )
                    db.segmentDao().upsertAll(mapped.updatedSegments)
                    db.projectDao().update(
                        project.copy(
                            castRegistryJson = gson.toJson(mapped.castCharacters),
                            currentStep = 3,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    )
                    finish(3, "Dubbing script & cast ready (${mapped.castCharacters.size} speakers)")
                }

                WorkflowMode.RECAP_TRANSLATE -> {
                    require(existingSegments.isNotEmpty()) { "Transcribe / OCR / SRT အရင်ထည့်ပါ။" }
                    var contextMemory = project.contextMemoryJson.ifBlank { "{}" }
                    if (config.runContextMemory) {
                        val memChunks = existingSegments.chunked(80)
                        for ((mIdx, chunk) in memChunks.withIndex()) {
                            report(2, "Building Story Context Memory ${mIdx + 1}/${memChunks.size}...", 10 + (mIdx * 12) / memChunks.size.coerceAtLeast(1))
                            val memPrompt = LlmPromptBuilder.buildContextMemoryPrompt(
                                contextMemory,
                                chunk.map { "[${it.orderIndex}] ${it.originalText}" }
                            )
                            runCatching {
                                contextMemory = LlmTranslationEngine.extractJsonBlock(
                                    LlmTranslationEngine.generateText(memPrompt, settings)
                                )
                            }
                        }
                    }

                    val updated = existingSegments.toMutableList()
                    val batches = existingSegments.chunked(20)
                    var prevTranslatedLine: String? = null
                    for ((bIdx, batch) in batches.withIndex()) {
                        report(2, "Translating recap batch ${bIdx + 1}/${batches.size}...", 25 + (bIdx * 55) / batches.size)
                        val firstIdx = batch.first().orderIndex
                        val before = updated.filter { it.orderIndex < firstIdx }.takeLast(3)
                        val after = existingSegments.filter { it.orderIndex > batch.last().orderIndex }.take(3)
                        val prompt = LlmPromptBuilder.buildRecapTranslatePrompt(batch, before, after, contextMemory, config)
                        val raw = LlmTranslationEngine.generateText(prompt, settings)
                        var translatedMap = LlmTranslationEngine.parseIdTextItemsJson(raw)

                        // Run local Burmese grammar auditor so banned endings / literary forms trigger repair
                        val grammarFlagged = mutableListOf<String>()
                        var auditPrev = prevTranslatedLine
                        batch.forEach { seg ->
                            val line = translatedMap[seg.orderIndex].orEmpty()
                            val issues = BurmeseGrammarAuditor.auditRecapLine(line, auditPrev)
                            if (issues.isNotEmpty()) {
                                grammarFlagged += "[${seg.orderIndex}]: ${issues.joinToString()}"
                            }
                            if (line.isNotBlank()) auditPrev = line
                        }

                        if ((config.runTranslationAuditor || grammarFlagged.isNotEmpty()) && translatedMap.isNotEmpty()) {
                            runCatching {
                                val baseAuditPrompt = LlmPromptBuilder.buildTranslationAuditorPrompt(batch, translatedMap)
                                val fullAuditPrompt = if (grammarFlagged.isNotEmpty()) {
                                    baseAuditPrompt + "\nGRAMMAR VIOLATIONS TO FIX:\n" + grammarFlagged.joinToString("\n")
                                } else baseAuditPrompt
                                val auditedRaw = LlmTranslationEngine.generateText(fullAuditPrompt, settings)
                                val audited = LlmTranslationEngine.parseIdTextItemsJson(auditedRaw)
                                if (audited.isNotEmpty()) {
                                    val merged = translatedMap.toMutableMap()
                                    audited.forEach { (k, v) -> if (v.isNotBlank()) merged[k] = v }
                                    translatedMap = merged
                                }
                            }
                        }

                        batch.forEach { seg ->
                            val txt = translatedMap[seg.orderIndex].orEmpty()
                            val idx = updated.indexOfFirst { it.id == seg.id }
                            if (idx >= 0 && txt.isNotBlank()) {
                                updated[idx] = updated[idx].copy(burmeseText = txt, status = SegmentStatus.TRANSLATED.name)
                                prevTranslatedLine = txt
                            }
                        }
                    }

                    db.segmentDao().upsertAll(updated)
                    db.projectDao().update(
                        project.copy(
                            contextMemoryJson = contextMemory,
                            currentStep = 3,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    )
                    finish(3, "Recap translation complete (${updated.size} lines)")
                }
            }
        } catch (ce: CancellationException) {
            markCancelled()
            throw ce
        } catch (t: Throwable) {
            fail(2, t)
        }
    }

    suspend fun runVoiceSynthesis(projectId: String) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val segments = db.segmentDao().getByProject(projectId)
            val renderCfg = db.renderConfigDao().getByProject(projectId) ?: RenderConfigEntity(projectId)
            val settings = settingsStore.getSnapshot()
            val profiles = db.voiceProfileDao().getAll().ifEmpty { TtsOrchestrator.defaultVoiceCatalog() }

            val updated = TtsOrchestrator.synthesizeProjectSegments(
                context = context,
                projectDir = projectDir(projectId),
                segments = segments,
                renderConfig = renderCfg,
                settings = settings,
                voiceProfiles = profiles,
                workflowMode = project.mode(),
                onSegmentReady = { seg -> db.segmentDao().upsert(seg) }
            ) { msg, pct -> report(3, msg, pct) }

            db.segmentDao().upsertAll(updated)
            db.projectDao().update(project.copy(currentStep = 4, updatedAtMs = System.currentTimeMillis()))
            finish(4, "Voiceover ready")
        } catch (ce: CancellationException) {
            markCancelled()
            throw ce
        } catch (t: Throwable) {
            fail(3, t)
        }
    }

    suspend fun runOwnVoiceSmartSplit(projectId: String, audioFile: File) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val segments = db.segmentDao().getByProject(projectId)
            val active = segments.filter { !it.isSkipped && it.burmeseText.isNotBlank() }
            require(active.isNotEmpty()) { "Script စာကြောင်းများ အရင်ထည့်ပါ။" }
            report(3, "Smart Split analyzing pauses...", 30)
            val dir = projectDir(projectId)
            val monoWav = File(dir, "own_voice_master.wav")
            AudioExtractor.decodeAudioToMonoWav(audioFile, monoWav, targetSampleRate = 24_000)
            val splits = OwnVoiceSmartSplitter.splitWavFileIntoSegments(monoWav, File(dir, "own_voice_parts"), active.size)
            val byId = segments.associateBy { it.id }.toMutableMap()
            active.forEachIndexed { idx, seg ->
                val (file, durMs) = splits[idx]
                byId[seg.id] = seg.copy(
                    ttsAudioPath = file.absolutePath,
                    ttsDurationMs = durMs,
                    status = SegmentStatus.TTS_READY.name
                )
            }
            db.segmentDao().upsertAll(segments.map { byId[it.id] ?: it })
            db.projectDao().update(project.copy(customAudioPath = audioFile.absolutePath, currentStep = 4, updatedAtMs = System.currentTimeMillis()))
            finish(4, "Own Voice Smart Split ready (${splits.size} parts)")
        } catch (ce: CancellationException) {
            markCancelled()
            throw ce
        } catch (t: Throwable) {
            fail(3, t)
        }
    }

    suspend fun runRenderAndExport(
        projectId: String,
        saveToGallery: Boolean = true,
        partIndex: Int? = null
    ) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val segments = db.segmentDao().getByProject(projectId)
            val renderCfg = db.renderConfigDao().getByProject(projectId) ?: RenderConfigEntity(projectId)
            val dir = projectDir(projectId)
            val partSuffix = if (partIndex != null) "_Part${partIndex + 1}" else ""
            val outMp4 = File(dir, "JiroCap_${project.id.take(6)}${partSuffix}_${System.currentTimeMillis()}.mp4")

            RenderEngine.renderProject(
                context = context,
                project = project,
                segments = segments,
                renderConfig = renderCfg,
                workDir = File(dir, "render_work"),
                outputMp4 = outMp4
            ) { msg, pct -> report(4, msg, pct) }

            if (saveToGallery) {
                GalleryExportHelper.saveMp4ToGallery(context, outMp4, "${project.title}${partSuffix}_JiroCap.mp4")
            }
            db.projectDao().update(project.copy(outputVideoPath = outMp4.absolutePath, updatedAtMs = System.currentTimeMillis()))
            finish(4, "Exported to Gallery: ${project.title}${partSuffix}_JiroCap.mp4")
        } catch (ce: CancellationException) {
            markCancelled()
            throw ce
        } catch (t: Throwable) {
            fail(4, t)
        }
    }

    /**
     * One-tap Auto All pipeline: Extract (if needed) -> Script -> TTS Voice -> GPU Render & Save to Gallery.
     */
    suspend fun runAutoFullPipeline(projectId: String, partIndex: Int? = null) {
        val project = db.projectDao().getById(projectId) ?: return
        val existingSegments = db.segmentDao().getByProject(projectId)
        if (project.mode() != WorkflowMode.ORIGINAL_RECAP && existingSegments.isEmpty()) {
            runExtractAudioOrOcr(projectId, useOcr = false, partIndex = partIndex)
            if (_progress.value.error != null) return
        }
        runScriptGeneration(projectId, forceReanalyzeVideo = false, partIndex = partIndex)
        if (_progress.value.error != null) return
        runVoiceSynthesis(projectId)
        if (_progress.value.error != null) return
        runRenderAndExport(projectId, saveToGallery = true, partIndex = partIndex)
    }

    /**
     * Post-review completion: after user edits Script in Step 3, runs TTS Voice -> GPU Render & Gallery save.
     */
    suspend fun runVoiceAndRender(projectId: String, partIndex: Int? = null) {
        runVoiceSynthesis(projectId)
        if (_progress.value.error != null) return
        runRenderAndExport(projectId, saveToGallery = true, partIndex = partIndex)
    }

    /**
     * Review-first flow: runs Extract (if needed) + Script Generation and stops cleanly for user Script review.
     */
    suspend fun runScriptForReview(projectId: String, partIndex: Int? = null): Boolean {
        val project = db.projectDao().getById(projectId) ?: return false
        val existingSegments = db.segmentDao().getByProject(projectId)
        if (project.mode() != WorkflowMode.ORIGINAL_RECAP && existingSegments.isEmpty()) {
            runExtractAudioOrOcr(projectId, useOcr = false, partIndex = partIndex)
            if (_progress.value.error != null) return false
        }
        runScriptGeneration(projectId, forceReanalyzeVideo = false, partIndex = partIndex)
        return _progress.value.error == null
    }
}
