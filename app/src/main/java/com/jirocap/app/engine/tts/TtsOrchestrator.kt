package com.jirocap.app.engine.tts

import android.content.Context
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.local.SynthesisFlowMode
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.AudioPcmDsp
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestrates JiroCap's 4 TTS engines (EdgeTTS, Nara Offline, Gemini TTS, VoxCPM2 — zero ElevenLabs).
 * Enforces Flow mode strictly on EdgeTTS (auto-Classic otherwise and on multi-voice Dubbing),
 * uses parameter-keyed WAV cache filenames so engine/voice/rate/pitch changes never serve stale audio,
 * and auto-falls back from EdgeTTS 403 -> gender-matched Gemini TTS.
 */
object TtsOrchestrator {

    fun resolveEffectiveFlowMode(
        engine: TtsEngineType,
        requested: SynthesisFlowMode,
        workflowMode: WorkflowMode = WorkflowMode.RECAP_TRANSLATE,
        hasMultipleVoices: Boolean = false
    ): SynthesisFlowMode {
        if (requested != SynthesisFlowMode.FLOW) {
            return SynthesisFlowMode.CLASSIC
        }
        if (workflowMode == WorkflowMode.DUBBING && hasMultipleVoices) {
            return SynthesisFlowMode.CLASSIC
        }
        // Flow (continuous paragraph synthesis) now supported across ALL 4 engines:
        // Edge TTS uses exact WordBoundary slicing; Nara, VoxCPM2, and Gemini use weighted pause-snapped slicing.
        return SynthesisFlowMode.FLOW
    }

    fun isEdgeBlocked403(error: Throwable): Boolean {
        val msg = error.message.orEmpty()
        return msg.contains("403") || msg.contains("Forbidden", ignoreCase = true)
    }

    fun fallbackGeminiVoiceFor(voiceId: String, genderHint: String = ""): String {
        val lower = voiceId.lowercase()
        val g = genderHint.lowercase()
        val isMale = g == "male" ||
            lower.contains("thiha") ||
            lower.contains("andrew") ||
            lower.contains("brian") ||
            lower.contains("william") ||
            lower.contains("remy") ||
            lower.contains("giuseppe") ||
            lower.contains("hyunsu") ||
            lower.contains("banyar") ||
            lower.contains("htet") ||
            lower.contains("puck") ||
            lower.contains("charon") ||
            lower.contains("male")
        return if (isMale) "Puck" else "Kore"
    }

    fun buildSegmentCacheKey(
        engine: TtsEngineType,
        voice: String,
        ratePercent: Int,
        pitchHz: Int,
        flowMode: SynthesisFlowMode,
        text: String
    ): String {
        val raw = "${engine.id}|$voice|$ratePercent|$pitchHz|${flowMode.id}|${text.trim()}"
        return (raw.hashCode().toLong() and 0xFFFFFFFFL).toString(16)
    }

    fun defaultVoiceCatalog(): List<VoiceProfileEntity> {
        val naraEntries = NaraTtsClient.VOICE_CATALOG.values.map { spec ->
            VoiceProfileEntity(
                id = spec.profileId,
                engineId = TtsEngineType.NARA_OFFLINE.id,
                displayName = spec.displayName,
                gender = spec.gender,
                voiceCode = spec.voiceKey,
                isDownloaded = false
            )
        }
        return buildList {
            // All 12 Edge TTS Free Neural Voices (2 Native Burmese + 10 Multilingual Neural)
            add(VoiceProfileEntity("edge_nilar", TtsEngineType.EDGE_TTS.id, "နီလာ · Nilar (MM Female)", "female", "my-MM-NilarNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_thiha", TtsEngineType.EDGE_TTS.id, "သီဟ · Thiha (MM Male)", "male", "my-MM-ThihaNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_andrew", TtsEngineType.EDGE_TTS.id, "Andrew · Edge Multilingual", "male", "en-US-AndrewMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_ava", TtsEngineType.EDGE_TTS.id, "Ava · Edge Multilingual", "female", "en-US-AvaMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_brian", TtsEngineType.EDGE_TTS.id, "Brian · Edge Multilingual", "male", "en-US-BrianMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_emma", TtsEngineType.EDGE_TTS.id, "Emma · Edge Multilingual", "female", "en-US-EmmaMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_william", TtsEngineType.EDGE_TTS.id, "William · Edge Multilingual", "male", "en-AU-WilliamMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_vivienne", TtsEngineType.EDGE_TTS.id, "Vivienne · Edge Multilingual", "female", "fr-FR-VivienneMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_remy", TtsEngineType.EDGE_TTS.id, "Remy · Edge Multilingual", "male", "fr-FR-RemyMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_giuseppe", TtsEngineType.EDGE_TTS.id, "Giuseppe · Edge Multilingual", "male", "it-IT-GiuseppeMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_hyunsu", TtsEngineType.EDGE_TTS.id, "Hyunsu · Edge Multilingual", "male", "ko-KR-HyunsuMultilingualNeural", isDownloaded = true))
            add(VoiceProfileEntity("edge_thalita", TtsEngineType.EDGE_TTS.id, "Thalita · Edge Multilingual", "female", "pt-BR-ThalitaMultilingualNeural", isDownloaded = true))
            addAll(naraEntries)
            add(VoiceProfileEntity("gemini_kore", TtsEngineType.GEMINI_TTS.id, "Gemini Kore (Female)", "female", "Kore", isDownloaded = true))
            add(VoiceProfileEntity("gemini_puck", TtsEngineType.GEMINI_TTS.id, "Gemini Puck (Male)", "male", "Puck", isDownloaded = true))
            add(VoiceProfileEntity("gemini_charon", TtsEngineType.GEMINI_TTS.id, "Gemini Charon (Deep Male)", "male", "Charon", isDownloaded = true))
            add(VoiceProfileEntity("gemini_aoede", TtsEngineType.GEMINI_TTS.id, "Gemini Aoede (Warm Female)", "female", "Aoede", isDownloaded = true))
            add(VoiceProfileEntity("voxcpm_custom", TtsEngineType.VOXCPM2.id, "VoxCPM2 Custom Clone", "neutral", "voxcpm2_clone", isDownloaded = true))
        }
    }

    suspend fun synthesizeProjectSegments(
        context: Context,
        projectDir: File,
        segments: List<SegmentEntity>,
        renderConfig: RenderConfigEntity,
        settings: AppSettings,
        voiceProfiles: List<VoiceProfileEntity>,
        workflowMode: WorkflowMode = WorkflowMode.RECAP_TRANSLATE,
        onSegmentReady: suspend (SegmentEntity) -> Unit = {},
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> {
        if (TtsEngineType.fromId(renderConfig.ttsEngineId) == TtsEngineType.VOXCPM2) {
            val reason = VoxCpmClient.preflightUnavailableReason(settings.voxCpmEndpointUrl)
            if (reason != null) {
                DiagnosticsLogger.warn(
                    "TTS",
                    "VoxCPM2 unavailable -> auto-switching this run to Edge TTS (my-MM-NilarNeural). Reason: $reason"
                )
                val edgeSegments = segments.map { s ->
                    if (s.assignedVoiceId.startsWith("my-MM")) s else s.copy(assignedVoiceId = "")
                }
                return synthesizeProjectSegments(
                    context = context,
                    projectDir = projectDir,
                    segments = edgeSegments,
                    renderConfig = renderConfig.copy(
                        ttsEngineId = TtsEngineType.EDGE_TTS.id,
                        ttsVoiceId = if (renderConfig.ttsVoiceId.startsWith("my-MM")) renderConfig.ttsVoiceId else "my-MM-NilarNeural"
                    ),
                    settings = settings,
                    voiceProfiles = voiceProfiles,
                    workflowMode = workflowMode,
                    onSegmentReady = onSegmentReady,
                    onProgress = onProgress
                )
            }
        }

        val ttsDir = File(projectDir, "tts").apply { mkdirs() }
        val engine = TtsEngineType.fromId(renderConfig.ttsEngineId)
        val activeSegments = segments.filter { !it.isSkipped && it.burmeseText.isNotBlank() }
        if (activeSegments.isEmpty()) return segments

        val distinctVoices = activeSegments
            .map { it.assignedVoiceId.ifBlank { renderConfig.ttsVoiceId } }
            .distinct()
        val hasMultipleVoices = distinctVoices.size > 1
        val flowMode = resolveEffectiveFlowMode(
            engine = engine,
            requested = SynthesisFlowMode.fromId(renderConfig.synthesisFlowModeId),
            workflowMode = workflowMode,
            hasMultipleVoices = hasMultipleVoices
        )

        // Flow Mode (Continuous paragraph synthesis across ALL 4 engines!)
        if (flowMode == SynthesisFlowMode.FLOW) {
            return try {
                if (engine == TtsEngineType.EDGE_TTS) {
                    synthesizeEdgeFlowGroups(ttsDir, segments, activeSegments, renderConfig, onSegmentReady, onProgress)
                } else {
                    synthesizeUniversalFlowGroups(
                        context = context,
                        ttsDir = ttsDir,
                        engine = engine,
                        allSegments = segments,
                        activeSegments = activeSegments,
                        config = renderConfig,
                        settings = settings,
                        voiceProfiles = voiceProfiles,
                        onSegmentReady = onSegmentReady,
                        onProgress = onProgress
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (engine == TtsEngineType.EDGE_TTS && isEdgeBlocked403(err) && settings.geminiKeyList().isNotEmpty()) {
                    DiagnosticsLogger.warn("TTS", "Edge TTS 403 in Flow mode -> falling back to Gemini TTS Flow")
                    synthesizeUniversalFlowGroups(
                        context = context,
                        ttsDir = ttsDir,
                        engine = TtsEngineType.GEMINI_TTS,
                        allSegments = segments,
                        activeSegments = activeSegments,
                        config = renderConfig.copy(ttsEngineId = TtsEngineType.GEMINI_TTS.id),
                        settings = settings,
                        voiceProfiles = voiceProfiles,
                        onSegmentReady = onSegmentReady,
                        onProgress = onProgress
                    )
                } else {
                    DiagnosticsLogger.warn("TTS", "Flow mode fallback to Classic: ${err.message}")
                    synthesizeClassic(context, ttsDir, segments, renderConfig, settings, voiceProfiles, onSegmentReady, onProgress)
                }
            }
        }

        return synthesizeClassic(context, ttsDir, segments, renderConfig, settings, voiceProfiles, onSegmentReady, onProgress)
    }

    internal fun recommendedWorkerCount(
        engine: TtsEngineType,
        voxServerUrl: String,
        geminiKeyCount: Int
    ): Int = when (engine) {
        TtsEngineType.EDGE_TTS -> 5
        TtsEngineType.GEMINI_TTS -> geminiKeyCount.coerceIn(1, 4)
        TtsEngineType.VOXCPM2 -> if (VoxCpmClient.normalizeServerUrl(voxServerUrl).orEmpty().contains(".modal.run", ignoreCase = true)) 4 else 1
        TtsEngineType.NARA_OFFLINE -> 1
    }

    private suspend fun synthesizeEdgeFlowGroups(
        ttsDir: File,
        allSegments: List<SegmentEntity>,
        activeSegments: List<SegmentEntity>,
        config: RenderConfigEntity,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> = coroutineScope {
        val updatedById = ConcurrentHashMap<String, SegmentEntity>()
        allSegments.forEach { updatedById[it.id] = it }
        val groups = activeSegments.chunked(6)
        val totalLines = activeSegments.size
        val doneLines = AtomicInteger(0)
        val sem = Semaphore(5)
        onProgress("Edge Flow TTS (5x parallel · ${groups.size} groups)...", 2)

        val jobs = groups.mapIndexed { gIdx, group ->
            async {
                sem.withPermit {
                    TaskPauseController.awaitIfPaused()
                    val voice = group.first().assignedVoiceId.ifBlank { config.ttsVoiceId.ifBlank { "my-MM-NilarNeural" } }
                    val expectedFiles = group.map { seg ->
                        val hash = buildSegmentCacheKey(
                            engine = TtsEngineType.EDGE_TTS,
                            voice = voice,
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            flowMode = SynthesisFlowMode.FLOW,
                            text = seg.burmeseText
                        )
                        File(ttsDir, "flow_${seg.orderIndex}_$hash.wav")
                    }
                    val allCached = expectedFiles.all { it.exists() && it.length() > 1000L }
                    if (allCached) {
                        group.forEachIndexed { i, seg ->
                            val f = expectedFiles[i]
                            val dur = AudioPcmDsp.readWavDurationMs(f)
                            val ready = seg.copy(ttsAudioPath = f.absolutePath, ttsDurationMs = dur, status = SegmentStatus.TTS_READY.name)
                            updatedById[seg.id] = ready
                            onSegmentReady(ready)
                        }
                        val done = doneLines.addAndGet(group.size)
                        onProgress("Edge Flow cached ($done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                        return@withPermit
                    }

                    val joinedText = group.joinToString(" ") { it.burmeseText.trim() }
                    val groupMp3 = File(ttsDir, "flow_group_$gIdx.mp3")
                    val groupWav = File(ttsDir, "flow_group_$gIdx.wav")

                    val res = EdgeTtsClient.synthesizeToMp3(
                        text = joinedText,
                        voiceName = voice,
                        ratePercent = config.ttsRatePercent,
                        pitchHz = config.ttsPitchHz,
                        enableWordBoundary = true,
                        outputFile = groupMp3
                    )
                    AudioExtractor.decodeAudioToMonoWav(groupMp3, groupWav, targetSampleRate = 24_000)
                    val pcm = AudioPcmDsp.readWavMono(groupWav)
                    val totalDurMs = (pcm.samples.size * 1000L) / pcm.sampleRate.coerceAtLeast(1)
                    val spans = EdgeTtsClient.computeFlowLineTimeSpans(
                        lines = group.map { it.burmeseText.trim() },
                        boundaries = res.wordBoundaries,
                        totalDurationMs = totalDurMs
                    )

                    group.forEachIndexed { idx, seg ->
                        val span = spans[idx]
                        val sIdx = ((span.startMs * pcm.sampleRate) / 1000L).toInt().coerceIn(0, pcm.samples.size)
                        val eIdx = ((span.endMs * pcm.sampleRate) / 1000L).toInt().coerceIn(sIdx, pcm.samples.size)
                        val rawSlice = pcm.samples.copyOfRange(sIdx, eIdx)
                        val trimmed = AudioPcmDsp.trimLongSilences(rawSlice, pcm.sampleRate, minSilenceMs = 900, keepSilenceMs = 250)
                        val outWav = expectedFiles[idx]
                        AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, outWav)
                        val durMs = (trimmed.size * 1000L) / pcm.sampleRate.coerceAtLeast(1)
                        val nextSeg = seg.copy(
                            ttsAudioPath = outWav.absolutePath,
                            ttsDurationMs = durMs,
                            status = SegmentStatus.TTS_READY.name
                        )
                        updatedById[seg.id] = nextSeg
                        onSegmentReady(nextSeg)
                    }
                    runCatching { groupMp3.delete() }
                    runCatching { groupWav.delete() }
                    val done = doneLines.addAndGet(group.size)
                    onProgress("Edge Flow TTS ($done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                }
            }
        }
        jobs.awaitAll()
        onProgress("Flow TTS Complete ($totalLines/$totalLines)", 100)
        allSegments.map { updatedById[it.id] ?: it }
    }

    /**
     * Universal Flow Mode for Nara Offline, VoxCPM2 Voice Clone, and Gemini TTS:
     * Synthesizes 3–5 consecutive lines (~260 chars max) as ONE continuous paragraph for smooth
     * storyteller cadence, then slices cleanly at natural sentence pauses via character-weighted
     * silence-valley detection (with 4x parallel GPU acceleration for VoxCPM2 Modal).
     */
    private suspend fun synthesizeUniversalFlowGroups(
        context: Context,
        ttsDir: File,
        engine: TtsEngineType,
        allSegments: List<SegmentEntity>,
        activeSegments: List<SegmentEntity>,
        config: RenderConfigEntity,
        settings: AppSettings,
        voiceProfiles: List<VoiceProfileEntity>,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> = coroutineScope {
        val groups = buildFlowParagraphGroups(activeSegments, config.ttsVoiceId, maxLines = 4, maxChars = 250)
        val totalLines = activeSegments.size
        val doneLines = AtomicInteger(0)
        val updatedById = java.util.concurrent.ConcurrentHashMap<String, SegmentEntity>()
        allSegments.forEach { updatedById[it.id] = it }

        val naraClient = if (engine == TtsEngineType.NARA_OFFLINE) NaraTtsClient(context) else null
        val workers = recommendedWorkerCount(engine, settings.voxCpmEndpointUrl, settings.geminiKeyList().size)
        val sem = Semaphore(workers)
        val voxQuality = when {
            settings.voxCpmTimesteps <= 10 -> VoxCpmQuality.PREVIEW
            settings.voxCpmTimesteps >= 18 -> VoxCpmQuality.MAX
            else -> VoxCpmQuality.FINAL
        }

        onProgress("Flow TTS (${engine.label} · ${groups.size} paragraphs)...", 2)

        val jobs = groups.mapIndexed { gIdx, group ->
            async {
                sem.withPermit {
                    TaskPauseController.awaitIfPaused()
                    val voice = group.first().assignedVoiceId.ifBlank { config.ttsVoiceId }
                    val expectedFiles = group.map { seg ->
                        val hash = buildSegmentCacheKey(
                            engine = engine,
                            voice = voice,
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            flowMode = SynthesisFlowMode.FLOW,
                            text = seg.burmeseText
                        )
                        File(ttsDir, "flow_${engine.id}_${seg.orderIndex}_$hash.wav")
                    }

                    val allCachedOnDisk = expectedFiles.all { it.exists() && it.length() > 1000L }
                    if (allCachedOnDisk) {
                        group.forEachIndexed { i, seg ->
                            val f = expectedFiles[i]
                            val dur = AudioPcmDsp.readWavDurationMs(f)
                            val ready = seg.copy(
                                ttsAudioPath = f.absolutePath,
                                ttsDurationMs = dur,
                                status = SegmentStatus.TTS_READY.name
                            )
                            updatedById[seg.id] = ready
                            onSegmentReady(ready)
                        }
                        val done = doneLines.addAndGet(group.size)
                        onProgress("Flow TTS cached ($done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                        return@withPermit
                    }

                    val joinedText = group.joinToString(" ") { line ->
                        val t = line.burmeseText.trim()
                        if (t.endsWith("။") || t.endsWith(".") || t.endsWith("?") || t.endsWith("!")) t else "$t။"
                    }
                    val groupWav = File(ttsDir, "uflow_${engine.id}_g$gIdx.wav")

                    when (engine) {
                        TtsEngineType.NARA_OFFLINE -> {
                            val client = naraClient ?: NaraTtsClient(context)
                            val speed = (1.0f + (config.ttsRatePercent / 100f)).coerceIn(0.75f, 1.35f)
                            val resolvedKey = if (voice.isBlank() || voice == "nara_mini") "shoon" else voice
                            client.synthesizeToWav(
                                text = joinedText,
                                voiceKey = resolvedKey,
                                speed = speed,
                                outWavFile = groupWav
                            )
                        }
                        TtsEngineType.GEMINI_TTS -> {
                            val geminiVoice = if (voice.contains("Neural", ignoreCase = true) || voice.isBlank()) {
                                fallbackGeminiVoiceFor(voice, group.first().speakerGender)
                            } else voice
                            GeminiTtsClient.synthesizeToWav(
                                text = joinedText,
                                voiceName = geminiVoice,
                                settings = settings,
                                outputWav = groupWav
                            )
                        }
                        TtsEngineType.VOXCPM2 -> {
                            val profile = voiceProfiles.firstOrNull { it.voiceCode == voice || it.id == voice }
                                ?: voiceProfiles.firstOrNull { it.engineId == TtsEngineType.VOXCPM2.id }
                            val refFile = profile?.referenceAudioPath?.let(::File)?.takeIf { it.exists() }
                                ?: throw IllegalStateException("VoxCPM2 အတွက် Reference အသံဖိုင် ရွေးထည့်ပေးပါ။")
                            VoxCpmClient.synthesizeClone(
                                serverUrl = settings.voxCpmEndpointUrl,
                                text = joinedText,
                                referenceAudioFile = refFile,
                                styleInstruction = profile.referenceTranscript.orEmpty(),
                                gender = profile.gender.ifBlank { "female" },
                                quality = voxQuality,
                                outFile = groupWav
                            )
                        }
                        TtsEngineType.EDGE_TTS -> error("Edge TTS uses WordBoundary Flow path")
                    }

                    val pcm = AudioPcmDsp.readWavMono(groupWav)
                    val spans = com.jirocap.app.engine.audio.OwnVoiceSmartSplitter.findWeightedSplitSpansMs(
                        samples = pcm.samples,
                        sampleRate = pcm.sampleRate,
                        lineWeights = group.map { it.burmeseText.trim().length.coerceAtLeast(1) }
                    )

                    group.forEachIndexed { idx, seg ->
                        val (startMs, endMs) = spans[idx]
                        val sIdx = ((startMs * pcm.sampleRate) / 1000L).toInt().coerceIn(0, pcm.samples.size)
                        val eIdx = ((endMs * pcm.sampleRate) / 1000L).toInt().coerceIn(sIdx, pcm.samples.size)
                        val rawSlice = pcm.samples.copyOfRange(sIdx, eIdx)
                        val trimmed = AudioPcmDsp.trimLongSilences(rawSlice, pcm.sampleRate, minSilenceMs = 900, keepSilenceMs = 220)
                        val outWav = expectedFiles[idx]
                        AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, outWav)
                        val durMs = (trimmed.size * 1000L) / pcm.sampleRate.coerceAtLeast(1)
                        val readySeg = seg.copy(
                            ttsAudioPath = outWav.absolutePath,
                            ttsDurationMs = durMs,
                            status = SegmentStatus.TTS_READY.name
                        )
                        updatedById[seg.id] = readySeg
                        onSegmentReady(readySeg)
                    }
                    runCatching { groupWav.delete() }
                    val done = doneLines.addAndGet(group.size)
                    onProgress("Flow TTS (${engine.label} · $done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                }
            }
        }

        jobs.awaitAll()
        onProgress("Flow TTS Complete ($totalLines/$totalLines)", 100)
        allSegments.map { updatedById[it.id] ?: it }
    }

    internal fun buildFlowParagraphGroups(
        segments: List<SegmentEntity>,
        defaultVoice: String,
        maxLines: Int = 4,
        maxChars: Int = 250
    ): List<List<SegmentEntity>> {
        val result = mutableListOf<List<SegmentEntity>>()
        var cur = mutableListOf<SegmentEntity>()
        var curVoice = ""
        var curChars = 0
        for (seg in segments) {
            val v = seg.assignedVoiceId.ifBlank { defaultVoice }
            val len = seg.burmeseText.trim().length
            val voiceChanged = cur.isNotEmpty() && v != curVoice
            val wouldOverflow = cur.isNotEmpty() && (cur.size >= maxLines || curChars + len > maxChars)
            if (voiceChanged || wouldOverflow) {
                result += cur
                cur = mutableListOf()
                curChars = 0
            }
            cur += seg
            curVoice = v
            curChars += len
        }
        if (cur.isNotEmpty()) result += cur
        return result
    }

    private suspend fun synthesizeClassic(
        context: Context,
        ttsDir: File,
        allSegments: List<SegmentEntity>,
        config: RenderConfigEntity,
        settings: AppSettings,
        voiceProfiles: List<VoiceProfileEntity>,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> {
        var activeEngine = TtsEngineType.fromId(config.ttsEngineId)
        val activeIndices = allSegments.indices.filter { !allSegments[it].isSkipped && allSegments[it].burmeseText.isNotBlank() }
        if (activeIndices.isEmpty()) return allSegments

        // Parallel 4x GPU workers for VoxCPM2 Modal fast server with instant disk-cache resume
        val normalizedVoxUrl = VoxCpmClient.normalizeServerUrl(settings.voxCpmEndpointUrl).orEmpty()
        if (activeEngine == TtsEngineType.VOXCPM2 && normalizedVoxUrl.contains(".modal.run", ignoreCase = true)) {
            return synthesizeVoxCpmParallel(
                ttsDir = ttsDir,
                allSegments = allSegments,
                activeIndices = activeIndices,
                config = config,
                settings = settings,
                voiceProfiles = voiceProfiles,
                onSegmentReady = onSegmentReady,
                onProgress = onProgress
            )
        }

        val naraClient = if (activeEngine == TtsEngineType.NARA_OFFLINE) NaraTtsClient(context) else null
        val workers = recommendedWorkerCount(activeEngine, settings.voxCpmEndpointUrl, settings.geminiKeyList().size)
        if (workers > 1 && (activeEngine == TtsEngineType.EDGE_TTS || activeEngine == TtsEngineType.GEMINI_TTS)) {
            return synthesizeParallelClassic(
                ttsDir = ttsDir,
                initialEngine = activeEngine,
                allSegments = allSegments,
                activeIndices = activeIndices,
                config = config,
                settings = settings,
                workers = workers,
                onSegmentReady = onSegmentReady,
                onProgress = onProgress
            )
        }
        val updated = allSegments.toMutableList()

        for ((step, idx) in activeIndices.withIndex()) {
            TaskPauseController.awaitIfPaused()
            val seg = updated[idx]
            val voice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }
            val cacheKey = buildSegmentCacheKey(
                engine = activeEngine,
                voice = voice,
                ratePercent = config.ttsRatePercent,
                pitchHz = config.ttsPitchHz,
                flowMode = SynthesisFlowMode.CLASSIC,
                text = seg.burmeseText
            )
            val wavFile = File(ttsDir, "seg_${seg.orderIndex}_$cacheKey.wav")
            if (wavFile.exists() && wavFile.length() > 1000L) {
                val cachedDur = if (seg.ttsAudioPath == wavFile.absolutePath && seg.ttsDurationMs > 0L) {
                    seg.ttsDurationMs
                } else {
                    AudioPcmDsp.readWavDurationMs(wavFile)
                }
                if (cachedDur > 0L) {
                    val resumed = seg.copy(
                        ttsAudioPath = wavFile.absolutePath,
                        ttsDurationMs = cachedDur,
                        status = SegmentStatus.TTS_READY.name
                    )
                    updated[idx] = resumed
                    if (seg.ttsAudioPath != wavFile.absolutePath || seg.ttsDurationMs != cachedDur) {
                        onSegmentReady(resumed)
                    }
                    onProgress("Resumed cached ${step + 1}/${activeIndices.size}...", ((step + 1) * 100) / activeIndices.size.coerceAtLeast(1))
                    continue
                }
            }

            onProgress("TTS ${step + 1}/${activeIndices.size} (${activeEngine.label})...", ((step + 1) * 100) / activeIndices.size.coerceAtLeast(1))

            try {
                when (activeEngine) {
                    TtsEngineType.EDGE_TTS -> {
                        val mp3 = File(ttsDir, "seg_${seg.orderIndex}_$cacheKey.mp3")
                        EdgeTtsClient.synthesizeToMp3(
                            text = seg.burmeseText,
                            voiceName = voice.ifBlank { "my-MM-NilarNeural" },
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            enableWordBoundary = false,
                            outputFile = mp3
                        )
                        AudioExtractor.decodeAudioToMonoWav(mp3, wavFile, targetSampleRate = 24_000)
                        val pcm = AudioPcmDsp.readWavMono(wavFile)
                        val trimmed = AudioPcmDsp.trimLongSilences(pcm.samples, pcm.sampleRate, minSilenceMs = 900, keepSilenceMs = 250)
                        AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, wavFile)
                    }
                    TtsEngineType.GEMINI_TTS -> {
                        val geminiVoice = if (voice.contains("Neural", ignoreCase = true) || voice.isBlank()) {
                            fallbackGeminiVoiceFor(voice, seg.speakerGender)
                        } else {
                            voice
                        }
                        GeminiTtsClient.synthesizeToWav(
                            text = seg.burmeseText,
                            voiceName = geminiVoice,
                            settings = settings,
                            outputWav = wavFile
                        )
                    }
                    TtsEngineType.NARA_OFFLINE -> {
                        val client = naraClient ?: NaraTtsClient(context)
                        val speed = (1.0f + (config.ttsRatePercent / 100f)).coerceIn(0.75f, 1.35f)
                        val resolvedKey = when {
                            voice.isBlank() || voice == "nara_mini" -> "shoon"
                            NaraTtsClient.VOICE_CATALOG.containsKey(voice) -> voice
                            else -> voice
                        }
                        client.synthesizeToWav(
                            text = seg.burmeseText,
                            voiceKey = resolvedKey,
                            speed = speed,
                            outWavFile = wavFile
                        )
                    }
                    TtsEngineType.VOXCPM2 -> {
                        val profile = voiceProfiles.firstOrNull { it.voiceCode == voice || it.id == voice }
                        val refFile = profile?.referenceAudioPath?.let(::File)?.takeIf { it.exists() }
                            ?: throw IllegalStateException("VoxCPM2 အတွက် Reference အသံဖိုင် ရွေးထည့်ပေးပါ။")
                        val quality = when {
                            settings.voxCpmTimesteps <= 10 -> VoxCpmQuality.PREVIEW
                            settings.voxCpmTimesteps >= 18 -> VoxCpmQuality.MAX
                            else -> VoxCpmQuality.FINAL
                        }
                        VoxCpmClient.synthesizeClone(
                            serverUrl = settings.voxCpmEndpointUrl,
                            text = seg.burmeseText,
                            referenceAudioFile = refFile,
                            styleInstruction = profile.referenceTranscript.orEmpty(),
                            gender = profile.gender.ifBlank { "female" },
                            quality = quality,
                            outFile = wavFile
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (activeEngine == TtsEngineType.EDGE_TTS && isEdgeBlocked403(err) && settings.geminiKeyList().isNotEmpty()) {
                    DiagnosticsLogger.warn("TTS", "Edge TTS 403 blocked -> switching to Gemini TTS fallback")
                    activeEngine = TtsEngineType.GEMINI_TTS
                    GeminiTtsClient.synthesizeToWav(
                        text = seg.burmeseText,
                        voiceName = fallbackGeminiVoiceFor(voice, seg.speakerGender),
                        settings = settings,
                        outputWav = wavFile
                    )
                } else {
                    throw err
                }
            }

            val durMs = AudioPcmDsp.readWavDurationMs(wavFile)
            val completedSeg = seg.copy(
                ttsAudioPath = wavFile.absolutePath,
                ttsDurationMs = durMs,
                status = SegmentStatus.TTS_READY.name
            )
            updated[idx] = completedSeg
            onSegmentReady(completedSeg)
        }
        onProgress("TTS Ready", 100)
        return updated
    }

    private suspend fun synthesizeParallelClassic(
        ttsDir: File,
        initialEngine: TtsEngineType,
        allSegments: List<SegmentEntity>,
        activeIndices: List<Int>,
        config: RenderConfigEntity,
        settings: AppSettings,
        workers: Int,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> = coroutineScope {
        val total = activeIndices.size
        val doneCount = AtomicInteger(0)
        val edgeBlocked403 = AtomicBoolean(false)
        val sem = Semaphore(workers)
        onProgress("TTS (${initialEngine.label} · ${workers}x parallel)...", 2)

        val jobs = activeIndices.map { idx ->
            async {
                sem.withPermit {
                    TaskPauseController.awaitIfPaused()
                    val seg = allSegments[idx]
                    val voice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }
                    var segEngine = if (initialEngine == TtsEngineType.EDGE_TTS && edgeBlocked403.get()) {
                        TtsEngineType.GEMINI_TTS
                    } else initialEngine

                    val cacheKey = buildSegmentCacheKey(
                        engine = segEngine,
                        voice = voice,
                        ratePercent = config.ttsRatePercent,
                        pitchHz = config.ttsPitchHz,
                        flowMode = SynthesisFlowMode.CLASSIC,
                        text = seg.burmeseText
                    )
                    val wavFile = File(ttsDir, "seg_${seg.orderIndex}_$cacheKey.wav")
                    val finalSeg = if (wavFile.exists() && wavFile.length() > 1000L) {
                        val cachedDur = AudioPcmDsp.readWavDurationMs(wavFile)
                        if (cachedDur > 0L) {
                            seg.copy(ttsAudioPath = wavFile.absolutePath, ttsDurationMs = cachedDur, status = SegmentStatus.TTS_READY.name)
                        } else null
                    } else null

                    val readySeg = if (finalSeg != null) {
                        finalSeg
                    } else {
                        try {
                            when (segEngine) {
                                TtsEngineType.EDGE_TTS -> {
                                    val mp3 = File(ttsDir, "seg_${seg.orderIndex}_$cacheKey.mp3")
                                    EdgeTtsClient.synthesizeToMp3(
                                        text = seg.burmeseText,
                                        voiceName = voice.ifBlank { "my-MM-NilarNeural" },
                                        ratePercent = config.ttsRatePercent,
                                        pitchHz = config.ttsPitchHz,
                                        enableWordBoundary = false,
                                        outputFile = mp3
                                    )
                                    AudioExtractor.decodeAudioToMonoWav(mp3, wavFile, targetSampleRate = 24_000)
                                    val pcm = AudioPcmDsp.readWavMono(wavFile)
                                    val trimmed = AudioPcmDsp.trimLongSilences(pcm.samples, pcm.sampleRate, minSilenceMs = 900, keepSilenceMs = 250)
                                    AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, wavFile)
                                    runCatching { mp3.delete() }
                                }
                                TtsEngineType.GEMINI_TTS -> {
                                    val geminiVoice = if (voice.contains("Neural", ignoreCase = true) || voice.isBlank()) {
                                        fallbackGeminiVoiceFor(voice, seg.speakerGender)
                                    } else voice
                                    GeminiTtsClient.synthesizeToWav(
                                        text = seg.burmeseText,
                                        voiceName = geminiVoice,
                                        settings = settings,
                                        outputWav = wavFile
                                    )
                                }
                                else -> error("Unsupported parallel classic engine: $segEngine")
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            if (segEngine == TtsEngineType.EDGE_TTS && isEdgeBlocked403(err) && settings.geminiKeyList().isNotEmpty()) {
                                if (edgeBlocked403.compareAndSet(false, true)) {
                                    DiagnosticsLogger.warn("TTS", "Edge TTS 403 blocked -> switching parallel workers to Gemini TTS")
                                }
                                GeminiTtsClient.synthesizeToWav(
                                    text = seg.burmeseText,
                                    voiceName = fallbackGeminiVoiceFor(voice, seg.speakerGender),
                                    settings = settings,
                                    outputWav = wavFile
                                )
                            } else {
                                throw err
                            }
                        }
                        val durMs = AudioPcmDsp.readWavDurationMs(wavFile)
                        seg.copy(ttsAudioPath = wavFile.absolutePath, ttsDurationMs = durMs, status = SegmentStatus.TTS_READY.name)
                    }

                    onSegmentReady(readySeg)
                    val done = doneCount.incrementAndGet()
                    onProgress("TTS ${done}/$total (${segEngine.label})...", (done * 100) / total.coerceAtLeast(1))
                    idx to readySeg
                }
            }
        }

        val updated = allSegments.toMutableList()
        jobs.awaitAll().forEach { (idx, seg) -> updated[idx] = seg }
        onProgress("TTS Ready ($total/$total)", 100)
        updated
    }

    private suspend fun synthesizeVoxCpmParallel(
        ttsDir: File,
        allSegments: List<SegmentEntity>,
        activeIndices: List<Int>,
        config: RenderConfigEntity,
        settings: AppSettings,
        voiceProfiles: List<VoiceProfileEntity>,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> = coroutineScope {
        val total = activeIndices.size
        val completedCount = AtomicInteger(0)
        val sem = Semaphore(4)
        val quality = when {
            settings.voxCpmTimesteps <= 10 -> VoxCpmQuality.PREVIEW
            settings.voxCpmTimesteps >= 18 -> VoxCpmQuality.MAX
            else -> VoxCpmQuality.FINAL
        }
        onProgress("VoxCPM2 Fast GPU (4x parallel · 0/$total)...", 1)

        val jobs = activeIndices.map { idx ->
            async {
                sem.withPermit {
                    TaskPauseController.awaitIfPaused()
                    val seg = allSegments[idx]
                    val voice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }
                    val cacheKey = buildSegmentCacheKey(
                        engine = TtsEngineType.VOXCPM2,
                        voice = voice,
                        ratePercent = config.ttsRatePercent,
                        pitchHz = config.ttsPitchHz,
                        flowMode = SynthesisFlowMode.CLASSIC,
                        text = seg.burmeseText
                    )
                    val wavFile = File(ttsDir, "seg_${seg.orderIndex}_$cacheKey.wav")
                    val readySeg = if (wavFile.exists() && wavFile.length() > 1000L) {
                        val dur = AudioPcmDsp.readWavDurationMs(wavFile)
                        if (dur > 0L) {
                            seg.copy(ttsAudioPath = wavFile.absolutePath, ttsDurationMs = dur, status = SegmentStatus.TTS_READY.name)
                        } else null
                    } else null

                    val finalSeg = if (readySeg != null) {
                        readySeg
                    } else {
                        val profile = voiceProfiles.firstOrNull { it.voiceCode == voice || it.id == voice }
                            ?: voiceProfiles.firstOrNull { it.engineId == TtsEngineType.VOXCPM2.id }
                        val refFile = profile?.referenceAudioPath?.let(::File)?.takeIf { it.exists() }
                            ?: throw IllegalStateException("VoxCPM2 အတွက် Reference အသံဖိုင် ရွေးထည့်ပေးပါ။")
                        VoxCpmClient.synthesizeClone(
                            serverUrl = settings.voxCpmEndpointUrl,
                            text = seg.burmeseText,
                            referenceAudioFile = refFile,
                            styleInstruction = profile.referenceTranscript.orEmpty(),
                            gender = profile.gender.ifBlank { "female" },
                            quality = quality,
                            outFile = wavFile
                        )
                        val durMs = AudioPcmDsp.readWavDurationMs(wavFile)
                        seg.copy(
                            ttsAudioPath = wavFile.absolutePath,
                            ttsDurationMs = durMs,
                            status = SegmentStatus.TTS_READY.name
                        )
                    }
                    onSegmentReady(finalSeg)
                    val done = completedCount.incrementAndGet()
                    onProgress("VoxCPM2 Fast GPU ($done/$total)...", (done * 100) / total.coerceAtLeast(1))
                    idx to finalSeg
                }
            }
        }

        val updated = allSegments.toMutableList()
        jobs.awaitAll().forEach { (idx, seg) -> updated[idx] = seg }
        onProgress("TTS Ready ($total/$total)", 100)
        updated
    }
}
