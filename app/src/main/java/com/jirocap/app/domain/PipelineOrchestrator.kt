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
import com.jirocap.app.engine.video.Mp4LosslessMerger
import com.jirocap.app.engine.video.RenderEngine
import com.jirocap.app.service.RenderForegroundService
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    private var progressPrefix: String = ""
    private var keepServiceRunning: Boolean = false

    private fun report(step: Int, msg: String, pct: Int) {
        val fullMsg = if (progressPrefix.isNotEmpty() && !msg.startsWith(progressPrefix)) "$progressPrefix$msg" else msg
        _progress.value = PipelineProgress(true, step, fullMsg, pct, null)
        RenderForegroundService.updateProgress(context, fullMsg, pct)
        if (fullMsg != lastLoggedMsg) {
            lastLoggedMsg = fullMsg
            DiagnosticsLogger.info("Step $step", "$fullMsg ($pct%)")
        }
    }

    private fun finish(step: Int, msg: String) {
        val fullMsg = if (progressPrefix.isNotEmpty() && !msg.startsWith(progressPrefix)) "$progressPrefix$msg" else msg
        if (keepServiceRunning) {
            _progress.value = PipelineProgress(true, step, fullMsg, 100, null)
            DiagnosticsLogger.success("Step $step", fullMsg)
            lastLoggedMsg = ""
        } else {
            _progress.value = PipelineProgress(false, step, fullMsg, 100, null)
            DiagnosticsLogger.success("Step $step", fullMsg)
            lastLoggedMsg = ""
            RenderForegroundService.stop(context)
        }
    }

    private fun fail(step: Int, err: Throwable) {
        val fullMsg = if (progressPrefix.isNotEmpty()) "$progressPrefix${err.message ?: "Error"}" else (err.message ?: "Error")
        DiagnosticsLogger.error("Pipeline", fullMsg, err)
        lastLoggedMsg = ""
        progressPrefix = ""
        keepServiceRunning = false
        _progress.value = PipelineProgress(false, step, fullMsg, 0, fullMsg)
        RenderForegroundService.stop(context)
    }

    fun markCancelled(reason: String = "Stopped by user (completed lines saved; tap again to resume)") {
        TaskPauseController.resume()
        DiagnosticsLogger.warn("Pipeline", reason)
        lastLoggedMsg = ""
        progressPrefix = ""
        keepServiceRunning = false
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

    private fun referenceSrtFile(projectId: String): File =
        File(projectDir(projectId), "reference_subtitles.srt")

    fun loadReferenceSrtCues(projectId: String): List<com.jirocap.app.data.local.SegmentEntity> {
        val file = referenceSrtFile(projectId)
        if (!file.exists() || file.length() == 0L) return emptyList()
        return runCatching { TranscriptionEngine.parseSrt(file.readText(Charsets.UTF_8), projectId) }
            .getOrDefault(emptyList())
    }

    suspend fun importReferenceSrt(projectId: String, rawText: String): Int = withContext(Dispatchers.IO) {
        val project = db.projectDao().getById(projectId) ?: return@withContext 0
        val parsed = TranscriptionEngine.parseSrt(rawText, projectId)
        if (parsed.isEmpty()) {
            DiagnosticsLogger.warn("SRT", "No timed lines found in reference subtitle/transcript")
            return@withContext 0
        }
        referenceSrtFile(projectId).writeText(rawText, Charsets.UTF_8)
        db.projectDao().update(
            project.copy(
                stage1CacheHash = "",
                updatedAtMs = System.currentTimeMillis()
            )
        )
        DiagnosticsLogger.success("SRT", "Attached ${parsed.size} reference SRT lines (Auto-Part ready)")
        parsed.size
    }

    suspend fun clearReferenceSrt(projectId: String) = withContext(Dispatchers.IO) {
        referenceSrtFile(projectId).delete()
        val project = db.projectDao().getById(projectId) ?: return@withContext
        db.projectDao().update(project.copy(stage1CacheHash = "", updatedAtMs = System.currentTimeMillis()))
        DiagnosticsLogger.info("SRT", "Cleared optional reference SRT")
    }

    private fun computeStage1CacheHash(project: ProjectEntity, partIndex: Int? = null): String {
        val refFile = referenceSrtFile(project.id)
        val refSig = if (refFile.exists() && refFile.length() > 0L) "${refFile.length()}_${refFile.lastModified()}" else "none"
        return "${project.sourceVideoPath}|${project.sourceDurationMs}|part=${partIndex ?: "full"}|ref=$refSig|stage1_v3"
    }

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

    suspend fun importSrt(projectId: String, srtText: String): Int = withContext(Dispatchers.IO) {
        val project = db.projectDao().getById(projectId) ?: return@withContext 0
        val parsed = TranscriptionEngine.parseSrt(srtText, projectId)
        if (parsed.isEmpty()) {
            DiagnosticsLogger.warn("SRT", "No timed lines found in imported subtitle/transcript")
            return@withContext 0
        }
        db.segmentDao().deleteByProject(projectId)
        db.segmentDao().upsertAll(parsed)
        referenceSrtFile(projectId).writeText(srtText, Charsets.UTF_8)
        db.projectDao().update(
            project.copy(
                stage1CacheHash = "",
                currentStep = 2,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        DiagnosticsLogger.success("SRT", "Imported ${parsed.size} timed lines")
        parsed.size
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

                    val refCues = loadReferenceSrtCues(projectId)
                    if (refCues.isNotEmpty()) {
                        DiagnosticsLogger.info(
                            "SRT",
                            "Using ${refCues.size} reference SRT lines for Original Recap [$partLabel]"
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
                        referenceSrtCues = refCues,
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
                            stage1CacheHash = computeStage1CacheHash(project, partIndex),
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

                    val mergedContextMemory = StoryMemoryBridge.withStoryContextPreservingMeta(
                        project.contextMemoryJson,
                        contextMemory
                    )
                    db.segmentDao().upsertAll(updated)
                    db.projectDao().update(
                        project.copy(
                            contextMemoryJson = mergedContextMemory,
                            stage1CacheHash = computeStage1CacheHash(project, partIndex),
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
        partIndex: Int? = null,
        customOutputFile: File? = null
    ) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val segments = db.segmentDao().getByProject(projectId)
            val renderCfg = db.renderConfigDao().getByProject(projectId) ?: RenderConfigEntity(projectId)
            val dir = projectDir(projectId)
            val partSuffix = if (partIndex != null) "_Part%02d".format(partIndex + 1) else ""
            val outMp4 = customOutputFile ?: File(dir, "JiroCap_${project.id.take(6)}${partSuffix}_${System.currentTimeMillis()}.mp4")
            outMp4.parentFile?.mkdirs()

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
            val latestProject = db.projectDao().getById(projectId) ?: project
            val nextContext = if (partIndex != null) {
                StoryMemoryBridge.markPartCompleted(latestProject.contextMemoryJson, partIndex)
            } else {
                latestProject.contextMemoryJson
            }
            db.projectDao().update(
                latestProject.copy(
                    outputVideoPath = outMp4.absolutePath,
                    contextMemoryJson = nextContext,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            val doneMsg = if (saveToGallery) {
                "Exported to Gallery: ${project.title}${partSuffix}_JiroCap.mp4"
            } else {
                "Rendered part: ${outMp4.name}"
            }
            finish(4, doneMsg)
        } catch (ce: CancellationException) {
            markCancelled()
            throw ce
        } catch (t: Throwable) {
            fail(4, t)
        }
    }

    /**
     * One-tap Auto All pipeline for a single pass (short video or specific manual part).
     */
    suspend fun runAutoFullPipeline(projectId: String, partIndex: Int? = null) {
        val project = db.projectDao().getById(projectId) ?: return
        keepServiceRunning = true
        try {
            val existingSegments = db.segmentDao().getByProject(projectId)
            if (project.mode() != WorkflowMode.ORIGINAL_RECAP && existingSegments.isEmpty()) {
                runExtractAudioOrOcr(projectId, useOcr = false, partIndex = partIndex)
                if (_progress.value.error != null) return
            }
            runScriptGeneration(projectId, forceReanalyzeVideo = false, partIndex = partIndex)
            if (_progress.value.error != null) return
            runVoiceSynthesis(projectId)
            if (_progress.value.error != null) return
            keepServiceRunning = false
            runRenderAndExport(projectId, saveToGallery = true, partIndex = partIndex)
        } finally {
            keepServiceRunning = false
            progressPrefix = ""
        }
    }

    /**
     * True unattended Auto 10-Minute Part-by-Part pipeline for long videos (>10 mins):
     * Automatically processes Part 1 -> Part 2 -> ... -> Part N sequentially, carrying Cast +
     * Story Continuity Memory across parts, saving each rendered 10-min part safely on disk & Gallery,
     * resting API keys briefly between parts, resuming cleanly from the next pending part on restart,
     * and optionally lossless-merging all parts into one seamless full movie MP4 at the end.
     */
    suspend fun runAutoTenMinPartsPipeline(
        projectId: String,
        saveEachPartToGallery: Boolean = true,
        autoMergeFullVideo: Boolean = true,
        cooldownSecondsBetweenParts: Int = 10
    ) = withContext(Dispatchers.IO) {
        val initialProject = db.projectDao().getById(projectId) ?: return@withContext
        val partCount = StoryMemoryBridge.computePartCount(initialProject.sourceDurationMs)
        if (partCount <= 1) {
            runAutoFullPipeline(projectId, partIndex = null)
            return@withContext
        }

        val dir = projectDir(projectId)
        val partsDir = File(dir, "auto_parts").apply { mkdirs() }
        keepServiceRunning = true
        try {
            for (pIdx in 0 until partCount) {
                TaskPauseController.awaitIfPaused()
                val curProj = db.projectDao().getById(projectId) ?: return@withContext
                val completedSet = StoryMemoryBridge.readCompletedParts(curProj.contextMemoryJson)
                val partFile = File(partsDir, "part_%02d.mp4".format(pIdx + 1))

                if (pIdx in completedSet && partFile.exists() && partFile.length() > 50_000L) {
                    DiagnosticsLogger.info(
                        "Auto10m",
                        "Skipping completed Part ${pIdx + 1}/$partCount (${partFile.length() / 1024} KB)"
                    )
                    continue
                }

                val partLabel = StoryMemoryBridge.formatPartLabel(curProj.sourceDurationMs, pIdx)
                progressPrefix = "[$partLabel · ${pIdx + 1}/$partCount] "
                DiagnosticsLogger.info("Auto10m", "Starting $partLabel (${pIdx + 1}/$partCount)")

                val existingSegs = db.segmentDao().getByProject(projectId)
                val partHash = computeStage1CacheHash(curProj, pIdx)
                val partScriptAlreadyReady = curProj.stage1CacheHash == partHash &&
                    existingSegs.any { !it.isSkipped && it.burmeseText.isNotBlank() }

                if (partScriptAlreadyReady) {
                    DiagnosticsLogger.info("Auto10m", "Reusing saved script for $partLabel (resuming at TTS/Render)")
                } else {
                    // Non-Original-Recap modes: if a full-movie SRT was imported, slice this 10-min part from it;
                    // otherwise extract & transcribe audio for this 10-min window.
                    if (curProj.mode() != WorkflowMode.ORIGINAL_RECAP) {
                        val allRef = loadReferenceSrtCues(projectId)
                        val (rStart, rEnd) = StoryMemoryBridge.computePartRangeMs(curProj.sourceDurationMs, pIdx)
                        val sliced = allRef
                            .filter { it.endMs > rStart && it.startMs < rEnd }
                            .mapIndexed { idx, cue ->
                                cue.copy(
                                    id = java.util.UUID.randomUUID().toString(),
                                    orderIndex = idx,
                                    beatId = "L${idx + 1}"
                                )
                            }
                        if (sliced.isNotEmpty()) {
                            DiagnosticsLogger.info("Auto10m", "Sliced ${sliced.size} imported SRT lines for $partLabel")
                            db.segmentDao().deleteByProject(projectId)
                            db.segmentDao().upsertAll(sliced)
                        } else {
                            runExtractAudioOrOcr(projectId, useOcr = false, partIndex = pIdx)
                            if (_progress.value.error != null) return@withContext
                        }
                    }

                    runScriptGeneration(projectId, forceReanalyzeVideo = false, partIndex = pIdx)
                    if (_progress.value.error != null) return@withContext
                }

                runVoiceSynthesis(projectId)
                if (_progress.value.error != null) return@withContext

                runRenderAndExport(
                    projectId = projectId,
                    saveToGallery = saveEachPartToGallery,
                    partIndex = pIdx,
                    customOutputFile = partFile
                )
                if (_progress.value.error != null) return@withContext

                // Clean temporary per-part caches so 2-3 hour movies never fill phone storage
                runCatching { File(dir, "render_work").deleteRecursively() }
                runCatching { File(dir, "stage1_tmp").deleteRecursively() }
                runCatching { File(dir, "tts_segments").deleteRecursively() }

                // Brief API key cooldown before automatically advancing to the next 10-minute part
                if (pIdx + 1 < partCount && cooldownSecondsBetweenParts > 0) {
                    for (sec in cooldownSecondsBetweenParts downTo 1) {
                        TaskPauseController.awaitIfPaused()
                        report(
                            4,
                            "Part ${pIdx + 1}/$partCount ပြီး · API Key နားနေသည် (${sec}s) -> Part ${pIdx + 2}/$partCount",
                            100
                        )
                        delay(1_000L)
                    }
                }
            }

            // All 10-minute parts done -> optional lossless merge into one full video
            progressPrefix = ""
            val renderedParts = (0 until partCount)
                .map { File(partsDir, "part_%02d.mp4".format(it + 1)) }
                .filter { it.exists() && it.length() > 50_000L }

            val finalProject = db.projectDao().getById(projectId) ?: initialProject
            if (autoMergeFullVideo && renderedParts.size > 1) {
                report(4, "Merging ${renderedParts.size}/$partCount parts into full video (lossless)...", 95)
                val fullOut = File(dir, "JiroCap_${finalProject.id.take(6)}_Full_${System.currentTimeMillis()}.mp4")
                Mp4LosslessMerger.mergeChunks(renderedParts, fullOut)
                GalleryExportHelper.saveMp4ToGallery(context, fullOut, "${finalProject.title}_Full_JiroCap.mp4")
                db.projectDao().update(
                    finalProject.copy(
                        outputVideoPath = fullOut.absolutePath,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                keepServiceRunning = false
                finish(4, "Auto 10-Min ပြီးပါပြီ (${renderedParts.size}/$partCount ပိုင်း + Full Video Gallery သိမ်းပြီး)")
            } else {
                keepServiceRunning = false
                finish(4, "Auto 10-Min ပြီးပါပြီ (${renderedParts.size}/$partCount ပိုင်း Gallery သိမ်းပြီး)")
            }
        } catch (ce: CancellationException) {
            markCancelled("Auto 10-Min stopped (ပြီးပြီးသားအပိုင်းများ သိမ်းထားပြီးပါပြီ · ပြန်နှိပ်ရင် ဆက်လုပ်ပါမည်)")
            throw ce
        } catch (t: Throwable) {
            fail(4, t)
        } finally {
            keepServiceRunning = false
            progressPrefix = ""
        }
    }

    suspend fun resetAutoPartsProgress(projectId: String) = withContext(Dispatchers.IO) {
        val project = db.projectDao().getById(projectId) ?: return@withContext
        runCatching { File(projectDir(projectId), "auto_parts").deleteRecursively() }
        db.projectDao().update(
            project.copy(
                contextMemoryJson = StoryMemoryBridge.clearCompletedParts(project.contextMemoryJson),
                stage1CacheHash = "",
                updatedAtMs = System.currentTimeMillis()
            )
        )
        DiagnosticsLogger.info("Auto10m", "Reset completed parts progress for ${project.title}")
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
