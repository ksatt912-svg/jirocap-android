package com.jirocap.app.domain

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.JiroCapDatabase
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.data.settings.SettingsStore
import com.jirocap.app.engine.ai.BurmeseGrammarAuditor
import com.jirocap.app.engine.ai.DubbingStudioEngine
import com.jirocap.app.engine.ai.LlmPromptBuilder
import com.jirocap.app.engine.ai.LlmTranslationEngine
import com.jirocap.app.engine.ai.OcrScriptLanguage
import com.jirocap.app.engine.ai.OriginalRecapEngine
import com.jirocap.app.engine.ai.TranscriptionEngine
import com.jirocap.app.engine.ai.VideoOcrEngine
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.OwnVoiceSmartSplitter
import com.jirocap.app.engine.tts.TtsOrchestrator
import com.jirocap.app.engine.video.GalleryExportHelper
import com.jirocap.app.engine.video.RenderEngine
import com.jirocap.app.service.RenderForegroundService
import com.jirocap.app.util.DiagnosticsLogger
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

    private fun report(step: Int, msg: String, pct: Int) {
        _progress.value = PipelineProgress(true, step, msg, pct, null)
        RenderForegroundService.updateProgress(context, msg, pct)
    }

    private fun finish(step: Int, msg: String) {
        _progress.value = PipelineProgress(false, step, msg, 100, null)
        RenderForegroundService.stop(context)
    }

    private fun fail(step: Int, err: Throwable) {
        DiagnosticsLogger.error("Pipeline", err.message ?: "Pipeline failed", err)
        _progress.value = PipelineProgress(false, step, err.message ?: "Error", 0, err.message)
        RenderForegroundService.stop(context)
    }

    private fun projectDir(projectId: String): File =
        File(context.filesDir, "projects/$projectId").apply { mkdirs() }

    suspend fun runExtractAudioOrOcr(
        projectId: String,
        useOcr: Boolean,
        ocrLang: OcrScriptLanguage = OcrScriptLanguage.CHINESE
    ) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val settings = settingsStore.getSnapshot()
            val dir = projectDir(projectId)
            val segments = if (useOcr) {
                report(1, "Reading hardcoded subtitles (ML Kit OCR)...", 10)
                VideoOcrEngine.extractHardcodedSubtitles(
                    videoPath = project.sourceVideoPath,
                    projectId = projectId,
                    durationMs = project.sourceDurationMs,
                    language = ocrLang
                ) { pct -> report(1, "OCR scanning frames ($pct%)...", pct) }
            } else {
                report(1, "Extracting audio for transcription...", 15)
                val wav = File(dir, "source_speech.wav")
                AudioExtractor.decodeAudioToMonoWav(File(project.sourceVideoPath), wav, targetSampleRate = 16_000)
                report(1, "Transcribing speech (Whisper/Gemini)...", 55)
                TranscriptionEngine.transcribeAudioFile(wav, projectId, settings)
            }
            db.segmentDao().deleteByProject(projectId)
            db.segmentDao().upsertAll(segments)
            db.projectDao().update(project.copy(currentStep = 2, updatedAtMs = System.currentTimeMillis()))
            finish(2, "Extracted ${segments.size} lines")
        } catch (t: Throwable) {
            fail(1, t)
        }
    }

    suspend fun importSrt(projectId: String, srtText: String) = withContext(Dispatchers.IO) {
        val project = db.projectDao().getById(projectId) ?: return@withContext
        val parsed = TranscriptionEngine.parseSrt(srtText, projectId)
        db.segmentDao().deleteByProject(projectId)
        db.segmentDao().upsertAll(parsed)
        db.projectDao().update(project.copy(currentStep = 2, updatedAtMs = System.currentTimeMillis()))
        DiagnosticsLogger.success("SRT", "Imported ${parsed.size} subtitle lines")
    }

    suspend fun runScriptGeneration(projectId: String, forceReanalyzeVideo: Boolean = false) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val settings = settingsStore.getSnapshot()
            val existingSegments = db.segmentDao().getByProject(projectId)
            val config = project.toScriptWritingConfig()

            when (project.mode()) {
                WorkflowMode.ORIGINAL_RECAP -> {
                    val cachedBeats = if (forceReanalyzeVideo) emptyList() else existingSegments
                    val cachedCast: List<CastCharacter> = runCatching {
                        gson.fromJson<List<CastCharacter>>(project.castRegistryJson, castListType)
                    }.getOrNull().orEmpty()

                    val (finalBeats, cast, ledger) = OriginalRecapEngine.runFull4StagePipeline(
                        projectId = projectId,
                        videoPath = project.sourceVideoPath,
                        durationMs = project.sourceDurationMs,
                        config = config,
                        settings = settings,
                        cachedStage1Beats = cachedBeats,
                        cachedCast = cachedCast
                    ) { msg, pct -> report(2, msg, pct) }

                    db.segmentDao().deleteByProject(projectId)
                    db.segmentDao().upsertAll(finalBeats)
                    db.projectDao().update(
                        project.copy(
                            castRegistryJson = gson.toJson(cast),
                            continuityLedgerJson = gson.toJson(ledger),
                            currentStep = 3,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    )
                    finish(3, "Original Recap ready (${finalBeats.size} beats)")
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
                        batch.forEach { seg ->
                            val txt = map[seg.orderIndex].orEmpty()
                            val idx = translated.indexOfFirst { it.id == seg.id }
                            if (idx >= 0 && txt.isNotBlank()) {
                                val pronounWarnings = BurmeseGrammarAuditor.auditDubbingPronouns(txt, seg.speakerGender)
                                if (pronounWarnings.isNotEmpty()) {
                                    DiagnosticsLogger.warn("Dubbing", "Line ${seg.orderIndex}: ${pronounWarnings.joinToString()}")
                                }
                                translated[idx] = translated[idx].copy(burmeseText = txt, status = SegmentStatus.TRANSLATED.name)
                            }
                        }
                    }

                    val voices = db.voiceProfileDao().getAll().ifEmpty { TtsOrchestrator.defaultVoiceCatalog() }
                    val mapped = DubbingStudioEngine.assignCastVoices(translated, cast, voices, project.dubUnsureVoiceId)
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
                        report(2, "Building Story Context Memory (mm name lock)...", 15)
                        val memPrompt = LlmPromptBuilder.buildContextMemoryPrompt(
                            contextMemory,
                            existingSegments.take(80).map { "[${it.orderIndex}] ${it.originalText}" }
                        )
                        runCatching {
                            contextMemory = LlmTranslationEngine.extractJsonBlock(
                                LlmTranslationEngine.generateText(memPrompt, settings)
                            )
                        }
                    }

                    val updated = existingSegments.toMutableList()
                    val batches = existingSegments.chunked(20)
                    for ((bIdx, batch) in batches.withIndex()) {
                        report(2, "Translating recap batch ${bIdx + 1}/${batches.size}...", 25 + (bIdx * 55) / batches.size)
                        val firstIdx = batch.first().orderIndex
                        val before = updated.filter { it.orderIndex < firstIdx }.takeLast(3)
                        val after = existingSegments.filter { it.orderIndex > batch.last().orderIndex }.take(3)
                        val prompt = LlmPromptBuilder.buildRecapTranslatePrompt(batch, before, after, contextMemory, config)
                        val raw = LlmTranslationEngine.generateText(prompt, settings)
                        var translatedMap = LlmTranslationEngine.parseIdTextItemsJson(raw)

                        if (config.runTranslationAuditor && translatedMap.isNotEmpty()) {
                            runCatching {
                                val auditPrompt = LlmPromptBuilder.buildTranslationAuditorPrompt(batch, translatedMap)
                                val auditedRaw = LlmTranslationEngine.generateText(auditPrompt, settings)
                                val audited = LlmTranslationEngine.parseIdTextItemsJson(auditedRaw)
                                if (audited.size == batch.size) translatedMap = audited
                            }
                        }
                        batch.forEach { seg ->
                            val txt = translatedMap[seg.orderIndex].orEmpty()
                            val idx = updated.indexOfFirst { it.id == seg.id }
                            if (idx >= 0 && txt.isNotBlank()) {
                                updated[idx] = updated[idx].copy(burmeseText = txt, status = SegmentStatus.TRANSLATED.name)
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
                voiceProfiles = profiles
            ) { msg, pct -> report(3, msg, pct) }

            db.segmentDao().upsertAll(updated)
            db.projectDao().update(project.copy(currentStep = 4, updatedAtMs = System.currentTimeMillis()))
            finish(4, "Voiceover ready")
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
        } catch (t: Throwable) {
            fail(3, t)
        }
    }

    suspend fun runRenderAndExport(projectId: String, saveToGallery: Boolean = true) = withContext(Dispatchers.IO) {
        try {
            val project = db.projectDao().getById(projectId) ?: error("Project not found")
            val segments = db.segmentDao().getByProject(projectId)
            val renderCfg = db.renderConfigDao().getByProject(projectId) ?: RenderConfigEntity(projectId)
            val dir = projectDir(projectId)
            val outMp4 = File(dir, "JiroCap_${project.id.take(6)}_${System.currentTimeMillis()}.mp4")

            RenderEngine.renderProject(
                context = context,
                project = project,
                segments = segments,
                renderConfig = renderCfg,
                workDir = File(dir, "render_work"),
                outputMp4 = outMp4
            ) { msg, pct -> report(4, msg, pct) }

            if (saveToGallery) {
                GalleryExportHelper.saveMp4ToGallery(context, outMp4, "${project.title}_JiroCap.mp4")
            }
            db.projectDao().update(project.copy(outputVideoPath = outMp4.absolutePath, updatedAtMs = System.currentTimeMillis()))
            finish(4, "Exported to Gallery: ${outMp4.name}")
        } catch (t: Throwable) {
            fail(4, t)
        }
    }
}
