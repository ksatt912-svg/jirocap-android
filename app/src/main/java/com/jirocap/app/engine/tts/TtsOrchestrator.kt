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
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.engine.ai.HttpFailureKind
import com.jirocap.app.engine.ai.NetworkRetryPolicy
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.AudioPcmDsp
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Adaptive concurrency gate for EdgeTTS WebSocket synthesis.
 * Starts at [maxLimit] (default 3) and steps down (3 -> 2 -> 1) on socket resets /
 * transient failures, recovering +1 after [cooldownMs] and 3 consecutive successes.
 */
internal class AdaptiveConcurrencyGate(
    private val maxLimit: Int,
    private val minLimit: Int = 1,
    private val cooldownMs: Long = 10_000L,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private var currentLimit: Int = maxLimit.coerceAtLeast(minLimit)
    private var inFlight: Int = 0
    private var lastStepDownMs: Long = 0L
    private var consecutiveSuccesses: Int = 0
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    suspend fun currentLimit(): Int = mutex.withLock { currentLimit }

    suspend fun acquire() {
        while (true) {
            val waitDeferred: CompletableDeferred<Unit>? = mutex.withLock {
                if (inFlight < currentLimit) {
                    inFlight++
                    null
                } else {
                    CompletableDeferred<Unit>().also { waiters.addLast(it) }
                }
            }
            if (waitDeferred == null) return
            try {
                waitDeferred.await()
            } catch (ce: CancellationException) {
                mutex.withLock {
                    waiters.remove(waitDeferred)
                    if (waitDeferred.isCompleted && !waitDeferred.isCancelled) {
                        wakeWaitersLocked()
                    }
                }
                throw ce
            }
        }
    }

    suspend fun release() {
        mutex.withLock {
            inFlight = (inFlight - 1).coerceAtLeast(0)
            wakeWaitersLocked()
        }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        return try {
            block()
        } finally {
            withContext(NonCancellable) {
                release()
            }
        }
    }

    suspend fun onTransientFailure(): Int = mutex.withLock {
        lastStepDownMs = nowMsProvider()
        consecutiveSuccesses = 0
        if (currentLimit > minLimit) {
            currentLimit = (currentLimit - 1).coerceAtLeast(minLimit)
        }
        currentLimit
    }

    suspend fun onSuccess(): Int = mutex.withLock {
        if (currentLimit < maxLimit && nowMsProvider() - lastStepDownMs >= cooldownMs) {
            consecutiveSuccesses++
            if (consecutiveSuccesses >= 3) {
                currentLimit = (currentLimit + 1).coerceAtMost(maxLimit)
                consecutiveSuccesses = 0
                wakeWaitersLocked()
            }
        }
        currentLimit
    }

    private fun wakeWaitersLocked() {
        val available = (currentLimit - inFlight).coerceAtLeast(0)
        repeat(available) {
            while (waiters.isNotEmpty()) {
                val next = waiters.removeFirst()
                if (next.complete(Unit)) break
            }
        }
    }
}

/**
 * Orchestrates JiroCap's 4 TTS engines (EdgeTTS, Nara Offline, Gemini TTS, VoxCPM2 — zero ElevenLabs).
 * Features adaptive EdgeTTS concurrency (3 -> 2 -> 1), voice lock (selected engine +
 * voice only, no engine/voice/model fallback ever), same-engine retry, supervisor-isolated
 * parallel workers with a failed-only retry pass, parameter-keyed WAV caching, atomic WAV
 * writes, and explicit Nara ONNX session cleanup.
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
        // Flow (continuous paragraph synthesis) supported across ALL 4 engines
        return SynthesisFlowMode.FLOW
    }

    /** Initial Gemini voice when the project voice belongs to another engine (not a mid-job switch). */
    fun geminiVoiceFor(voiceId: String, genderHint: String = ""): String {
        return if (isMaleVoiceHint(voiceId, genderHint)) "Puck" else "Kore"
    }

    private fun isMaleVoiceHint(voiceId: String, genderHint: String = ""): Boolean {
        val lower = voiceId.lowercase()
        val g = genderHint.lowercase()
        return g == "male" ||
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
    }

    fun buildSegmentCacheKey(
        engine: TtsEngineType,
        voice: String,
        ratePercent: Int,
        pitchHz: Int,
        flowMode: SynthesisFlowMode,
        text: String
    ): String {
        val raw = "v3|${engine.id}|$voice|$ratePercent|$pitchHz|${flowMode.id}|${text.trim()}" // v3: invalidate pre-voice-lock mixed cache
        return (raw.hashCode().toLong() and 0xFFFFFFFFL).toString(16)
    }

    internal fun cacheFileFor(
        ttsDir: File,
        engine: TtsEngineType,
        seg: SegmentEntity,
        voice: String,
        ratePercent: Int,
        pitchHz: Int,
        flowMode: SynthesisFlowMode
    ): File {
        val hash = buildSegmentCacheKey(
            engine = engine,
            voice = voice,
            ratePercent = ratePercent,
            pitchHz = pitchHz,
            flowMode = flowMode,
            text = seg.burmeseText
        )
        val name = when {
            flowMode == SynthesisFlowMode.FLOW && engine == TtsEngineType.EDGE_TTS ->
                "flow_${seg.orderIndex}_$hash.wav"
            flowMode == SynthesisFlowMode.FLOW ->
                "flow_${engine.id}_${seg.orderIndex}_$hash.wav"
            else ->
                "seg_${seg.orderIndex}_$hash.wav"
        }
        return File(ttsDir, name)
    }

    internal fun isValidAudioWav(file: File): Long {
        if (!file.exists() || file.length() <= 1000L) return 0L
        return AudioPcmDsp.readWavDurationMs(file).coerceAtLeast(0L)
    }

    internal fun resolveVoiceForEngine(
        engine: TtsEngineType,
        rawVoice: String,
        genderHint: String = ""
    ): String = when (engine) {
        TtsEngineType.EDGE_TTS -> rawVoice.ifBlank { "my-MM-NilarNeural" }
        TtsEngineType.GEMINI_TTS -> if (rawVoice.contains("Neural", ignoreCase = true) || rawVoice.isBlank()) {
            geminiVoiceFor(rawVoice, genderHint)
        } else {
            rawVoice
        }
        TtsEngineType.NARA_OFFLINE -> when {
            rawVoice.isBlank() || rawVoice == "nara_mini" || rawVoice.contains("Neural", ignoreCase = true) ->
                if (isMaleVoiceHint(rawVoice, genderHint)) "ko-banyar" else "shoon"
            NaraTtsClient.VOICE_CATALOG.containsKey(rawVoice) -> rawVoice
            else -> rawVoice
        }
        TtsEngineType.VOXCPM2 -> rawVoice
    }

    /**
     * Reuses an existing TTS_READY WAV when valid (>1 KB, valid WAV header) and matching
     * the selected engine's cache key only (voice lock: other engines' audio never reused).
     */
    internal fun findReusableReadySegment(
        seg: SegmentEntity,
        ttsDir: File,
        primaryEngine: TtsEngineType,
        primaryVoice: String,
        ratePercent: Int,
        pitchHz: Int,
        flowMode: SynthesisFlowMode
    ): SegmentEntity? {
        val candidateFiles = LinkedHashMap<String, File>()
        fun addCandidate(engine: TtsEngineType, voice: String, mode: SynthesisFlowMode) {
            val f = cacheFileFor(ttsDir, engine, seg, voice, ratePercent, pitchHz, mode)
            candidateFiles[f.name] = f
        }

        addCandidate(primaryEngine, primaryVoice, flowMode)

        if (seg.status == SegmentStatus.TTS_READY.name && !seg.ttsAudioPath.isNullOrBlank()) {
            val existing = File(seg.ttsAudioPath)
            if (existing.name in candidateFiles) {
                val dur = isValidAudioWav(existing)
                if (dur > 0L) {
                    return seg.copy(
                        ttsAudioPath = existing.absolutePath,
                        ttsDurationMs = dur,
                        status = SegmentStatus.TTS_READY.name
                    )
                }
            }
        }

        for (candidate in candidateFiles.values) {
            val dur = isValidAudioWav(candidate)
            if (dur > 0L) {
                return seg.copy(
                    ttsAudioPath = candidate.absolutePath,
                    ttsDurationMs = dur,
                    status = SegmentStatus.TTS_READY.name
                )
            }
        }
        return null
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
                // Voice lock: never auto-switch VoxCPM2 -> Edge.
                throw IllegalStateException(
                    "VoxCPM2 unavailable: $reason — engine မပြောင်းပါ (အသံမရောရန်)။ " +
                        "Server ပြင်ပြီး ပြန်နှိပ်ပါ၊ ပြီးပြီးသား segment တွေ သိမ်းထားပါတယ်။"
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
                    synthesizeEdgeFlowGroups(ttsDir, segments, activeSegments, renderConfig, settings, onSegmentReady, onProgress)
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
                // Voice lock: Flow failure retries the SAME engine/voice in Classic mode only.
                DiagnosticsLogger.warn("TTS", "Flow mode failed (${err.message}) -> same-engine Classic retry")
                synthesizeClassic(context, ttsDir, segments, renderConfig, settings, voiceProfiles, onSegmentReady, onProgress)
            }
        }

        return synthesizeClassic(context, ttsDir, segments, renderConfig, settings, voiceProfiles, onSegmentReady, onProgress)
    }

    internal fun recommendedWorkerCount(
        engine: TtsEngineType,
        voxServerUrl: String,
        geminiKeyCount: Int
    ): Int = when (engine) {
        TtsEngineType.EDGE_TTS -> 3
        TtsEngineType.GEMINI_TTS -> geminiKeyCount.coerceIn(1, 4)
        TtsEngineType.VOXCPM2 -> if (VoxCpmClient.normalizeServerUrl(voxServerUrl).orEmpty().contains(".modal.run", ignoreCase = true)) 4 else 1
        TtsEngineType.NARA_OFFLINE -> 1
    }

    private suspend fun synthesizeEdgeFlowGroups(
        ttsDir: File,
        allSegments: List<SegmentEntity>,
        activeSegments: List<SegmentEntity>,
        config: RenderConfigEntity,
        settings: AppSettings,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> = supervisorScope {
        val updatedById = ConcurrentHashMap<String, SegmentEntity>()
        allSegments.forEach { updatedById[it.id] = it }
        val groups = buildFlowParagraphGroups(activeSegments, config.ttsVoiceId, maxLines = 6, maxChars = 360)
        val totalLines = activeSegments.size
        val doneLines = AtomicInteger(0)
        val gate = AdaptiveConcurrencyGate(maxLimit = recommendedWorkerCount(TtsEngineType.EDGE_TTS, "", 0))
        onProgress("Edge Flow TTS (${gate.currentLimit()}x adaptive · ${groups.size} groups)...", 2)

        suspend fun runGroup(gIdx: Int, group: List<SegmentEntity>) {
                gate.withPermit {
                    TaskPauseController.awaitIfPaused()
                    val voice = group.first().assignedVoiceId.ifBlank { config.ttsVoiceId.ifBlank { "my-MM-NilarNeural" } }
                    val reused = group.map { seg ->
                        findReusableReadySegment(
                            seg = seg,
                            ttsDir = ttsDir,
                            primaryEngine = TtsEngineType.EDGE_TTS,
                            primaryVoice = voice,
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            flowMode = SynthesisFlowMode.FLOW
                        )
                    }
                    if (reused.all { it != null }) {
                        reused.filterNotNull().forEach { ready ->
                            updatedById[ready.id] = ready
                            onSegmentReady(ready)
                        }
                        val done = doneLines.addAndGet(group.size)
                        onProgress("Edge Flow cached ($done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                        return@withPermit
                    }

                    val expectedFiles = group.map { seg ->
                        cacheFileFor(
                            ttsDir = ttsDir,
                            engine = TtsEngineType.EDGE_TTS,
                            seg = seg,
                            voice = voice,
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            flowMode = SynthesisFlowMode.FLOW
                        )
                    }
                    val joinedText = group.joinToString(" ") { it.burmeseText.trim() }
                    val groupMp3 = File(ttsDir, "flow_group_$gIdx.mp3")
                    val groupWav = File(ttsDir, "flow_group_$gIdx.wav")

                    try {
                        val res = EdgeTtsClient.synthesizeToMp3(
                            text = joinedText,
                            voiceName = voice,
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            enableWordBoundary = true,
                            outputFile = groupMp3,
                            onTransientFailure = { err ->
                                if (NetworkRetryPolicy.isConnectionResetOrIo(err) || NetworkRetryPolicy.isRetryable(NetworkRetryPolicy.classifyFailure(err))) {
                                    val newLimit = gate.onTransientFailure()
                                    DiagnosticsLogger.warn("TTS", "Edge Flow stepped down concurrency to ${newLimit}x after socket reset")
                                }
                            }
                        )
                        AudioExtractor.decodeAudioToMonoWav(
                            inputFile = groupMp3,
                            outputWav = groupWav,
                            targetSampleRate = 24_000,
                            allowEmptySilenceFallback = false
                        )
                        val pcm = AudioPcmDsp.readWavMono(groupWav)
                        check(pcm.samples.isNotEmpty() && AudioPcmDsp.computeRms(pcm.samples) > 1e-4) {
                            "Edge Flow decoded silent audio for group $gIdx"
                        }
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
                            HttpClientProvider.writeToFileAtomically(outWav) { tmp ->
                                AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, tmp)
                            }
                            val durMs = (trimmed.size * 1000L) / pcm.sampleRate.coerceAtLeast(1)
                            val nextSeg = seg.copy(
                                ttsAudioPath = outWav.absolutePath,
                                ttsDurationMs = durMs,
                                status = SegmentStatus.TTS_READY.name
                            )
                            updatedById[seg.id] = nextSeg
                            onSegmentReady(nextSeg)
                        }
                        gate.onSuccess()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        if (NetworkRetryPolicy.isConnectionResetOrIo(err) || NetworkRetryPolicy.isRetryable(NetworkRetryPolicy.classifyFailure(err))) {
                            val newLimit = gate.onTransientFailure()
                            DiagnosticsLogger.warn("TTS", "Edge Flow stepped down concurrency to ${newLimit}x after error: ${err.message}")
                        }
                        throw err
                    } finally {
                        runCatching { groupMp3.delete() }
                        runCatching { groupWav.delete() }
                    }

                    val done = doneLines.addAndGet(group.size)
                    onProgress("Edge Flow TTS ($done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                }
        }
        // Supervisor isolation: one group failing never cancels siblings; failed-only retry pass.
        val firstPass = groups.mapIndexed { gIdx, group ->
            async {
                try { runGroup(gIdx, group); null }
                catch (ce: CancellationException) { throw ce }
                catch (t: Throwable) { gIdx to t }
            }
        }.awaitAll()
        val failedGroups = firstPass.filterNotNull()
        if (failedGroups.isNotEmpty()) {
            DiagnosticsLogger.warn("TTS", "Edge Flow: ${failedGroups.size} group(s) failed; retrying failed only at 1x")
            var stillFailed: Throwable? = null
            for ((gIdx, _) in failedGroups) {
                try { runGroup(gIdx, groups[gIdx]) }
                catch (ce: CancellationException) { throw ce }
                catch (t: Throwable) { if (stillFailed == null) stillFailed = t }
            }
            if (stillFailed != null) {
                throw IllegalStateException(
                    "Edge TTS မအောင်မြင်ပါ: ${stillFailed.message} — engine/voice မပြောင်းပါ။ " +
                        "ပြီးပြီးသားတွေ သိမ်းထားပါတယ်၊ ပြန်နှိပ်ရင် ကျန်တာပဲ ဆက်လုပ်ပါမည်။", stillFailed
                )
            }
        }
        onProgress("Flow TTS Complete ($totalLines/$totalLines)", 100)
        allSegments.map { updatedById[it.id] ?: it }
    }

    /**
     * Universal Flow Mode for Nara Offline, VoxCPM2 Voice Clone, and Gemini TTS:
     * Synthesizes 3–5 consecutive lines (~250 chars max) as ONE continuous paragraph for smooth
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
    ): List<SegmentEntity> {
        val naraClient = if (engine == TtsEngineType.NARA_OFFLINE) NaraTtsClient(context) else null
        try {
            return supervisorScope {
                val groups = buildFlowParagraphGroups(activeSegments, config.ttsVoiceId, maxLines = 4, maxChars = 250)
                val totalLines = activeSegments.size
                val doneLines = AtomicInteger(0)
                val updatedById = ConcurrentHashMap<String, SegmentEntity>()
                allSegments.forEach { updatedById[it.id] = it }

                val workers = recommendedWorkerCount(engine, settings.voxCpmEndpointUrl, settings.geminiKeyList().size)
                val sem = Semaphore(workers)
                val voxQuality = when {
                    settings.voxCpmTimesteps <= 10 -> VoxCpmQuality.PREVIEW
                    settings.voxCpmTimesteps >= 18 -> VoxCpmQuality.MAX
                    else -> VoxCpmQuality.FINAL
                }

                onProgress("Flow TTS (${engine.label} · ${groups.size} paragraphs)...", 2)

                suspend fun runGroup(gIdx: Int, group: List<SegmentEntity>) {
                        sem.withPermit {
                            TaskPauseController.awaitIfPaused()
                            val rawVoice = group.first().assignedVoiceId.ifBlank { config.ttsVoiceId }
                            val resolvedVoice = resolveVoiceForEngine(engine, rawVoice, group.first().speakerGender)

                            val reused = group.map { seg ->
                                findReusableReadySegment(
                                    seg = seg,
                                    ttsDir = ttsDir,
                                    primaryEngine = engine,
                                    primaryVoice = resolvedVoice,
                                    ratePercent = config.ttsRatePercent,
                                    pitchHz = config.ttsPitchHz,
                                    flowMode = SynthesisFlowMode.FLOW
                                )
                            }
                            if (reused.all { it != null }) {
                                reused.filterNotNull().forEach { ready ->
                                    updatedById[ready.id] = ready
                                    onSegmentReady(ready)
                                }
                                val done = doneLines.addAndGet(group.size)
                                onProgress("Flow TTS cached ($done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                                return@withPermit
                            }

                            val expectedFiles = group.map { seg ->
                                cacheFileFor(
                                    ttsDir = ttsDir,
                                    engine = engine,
                                    seg = seg,
                                    voice = resolvedVoice,
                                    ratePercent = config.ttsRatePercent,
                                    pitchHz = config.ttsPitchHz,
                                    flowMode = SynthesisFlowMode.FLOW
                                )
                            }
                            val joinedText = group.joinToString(" ") { line ->
                                val t = line.burmeseText.trim()
                                if (t.endsWith("။") || t.endsWith(".") || t.endsWith("?") || t.endsWith("!")) t else "$t။"
                            }
                            val groupWav = File(ttsDir, "uflow_${engine.id}_g$gIdx.wav")

                            try {
                                when (engine) {
                                    TtsEngineType.NARA_OFFLINE -> {
                                        val client = naraClient ?: NaraTtsClient(context)
                                        val speed = (1.0f + (config.ttsRatePercent / 100f)).coerceIn(0.75f, 1.35f)
                                        // Voice lock: exact selected Nara voice; download it if missing.
                                        if (!client.isVoiceInstalled(resolvedVoice)) {
                                            client.ensureModelDownloaded(resolvedVoice)
                                        }
                                        val resolvedKey = resolvedVoice
                                        client.synthesizeToWav(
                                            text = joinedText,
                                            voiceKey = resolvedKey,
                                            speed = speed,
                                            outWavFile = groupWav
                                        )
                                    }
                                    TtsEngineType.GEMINI_TTS -> {
                                        GeminiTtsClient.synthesizeToWav(
                                            text = joinedText,
                                            voiceName = resolvedVoice,
                                            settings = settings,
                                            outputWav = groupWav
                                        )
                                    }
                                    TtsEngineType.VOXCPM2 -> {
                                        val profile = voiceProfiles.firstOrNull { it.voiceCode == rawVoice || it.id == rawVoice }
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
                                    HttpClientProvider.writeToFileAtomically(outWav) { tmp ->
                                        AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, tmp)
                                    }
                                    val durMs = (trimmed.size * 1000L) / pcm.sampleRate.coerceAtLeast(1)
                                    val readySeg = seg.copy(
                                        ttsAudioPath = outWav.absolutePath,
                                        ttsDurationMs = durMs,
                                        status = SegmentStatus.TTS_READY.name
                                    )
                                    updatedById[seg.id] = readySeg
                                    onSegmentReady(readySeg)
                                }
                            } finally {
                                runCatching { groupWav.delete() }
                            }
                            val done = doneLines.addAndGet(group.size)
                            onProgress("Flow TTS (${engine.label} · $done/$totalLines)...", (done * 100) / totalLines.coerceAtLeast(1))
                        }
                }
                val firstPass = groups.mapIndexed { gIdx, group ->
                    async {
                        try { runGroup(gIdx, group); null }
                        catch (ce: CancellationException) { throw ce }
                        catch (t: Throwable) { gIdx to t }
                    }
                }.awaitAll()
                val failedGroups = firstPass.filterNotNull()
                if (failedGroups.isNotEmpty()) {
                    DiagnosticsLogger.warn("TTS", "Flow ${engine.label}: ${failedGroups.size} group(s) failed; retrying failed only at 1x")
                    var stillFailed: Throwable? = null
                    for ((gIdx, _) in failedGroups) {
                        try { runGroup(gIdx, groups[gIdx]) }
                        catch (ce: CancellationException) { throw ce }
                        catch (t: Throwable) { if (stillFailed == null) stillFailed = t }
                    }
                    if (stillFailed != null) {
                        throw IllegalStateException(
                            "${engine.label} TTS မအောင်မြင်ပါ: ${stillFailed.message} — engine/voice မပြောင်းပါ။ " +
                                "ပြီးပြီးသားတွေ သိမ်းထားပါတယ်၊ ပြန်နှိပ်ရင် ကျန်တာပဲ ဆက်လုပ်ပါမည်။", stillFailed
                        )
                    }
                }
                onProgress("Flow TTS Complete ($totalLines/$totalLines)", 100)
                allSegments.map { updatedById[it.id] ?: it }
            }
        } finally {
            runCatching { naraClient?.release() }
        }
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
        val activeEngine = TtsEngineType.fromId(config.ttsEngineId)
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

        val workers = recommendedWorkerCount(activeEngine, settings.voxCpmEndpointUrl, settings.geminiKeyList().size)
        if (workers > 1 && (activeEngine == TtsEngineType.EDGE_TTS || activeEngine == TtsEngineType.GEMINI_TTS)) {
            val lazyNara = lazy { NaraTtsClient(context) }
            val edgeGate = AdaptiveConcurrencyGate(maxLimit = workers)
            try {
                return synthesizeParallelClassicInternal(
                    ttsDir = ttsDir,
                    initialEngine = activeEngine,
                    allSegments = allSegments,
                    activeIndices = activeIndices,
                    config = config,
                    settings = settings,
                    workers = workers,
                    installedNaraVoicesProvider = {
                        if (lazyNara.isInitialized()) lazyNara.value.installedVoiceKeys()
                        else NaraTtsClient(context).installedVoiceKeys()
                    },
                    edgeSynthFn = { seg, voice, mp3, wav ->
                        try {
                            EdgeTtsClient.synthesizeToMp3(
                                text = seg.burmeseText,
                                voiceName = voice.ifBlank { "my-MM-NilarNeural" },
                                ratePercent = config.ttsRatePercent,
                                pitchHz = config.ttsPitchHz,
                                enableWordBoundary = false,
                                outputFile = mp3,
                                onTransientFailure = { err ->
                                    if (NetworkRetryPolicy.isConnectionResetOrIo(err) || NetworkRetryPolicy.isRetryable(NetworkRetryPolicy.classifyFailure(err))) {
                                        val newLimit = edgeGate.onTransientFailure()
                                        DiagnosticsLogger.warn("TTS", "EdgeTTS stepped down concurrency to ${newLimit}x after socket reset")
                                    }
                                }
                            )
                            AudioExtractor.decodeAudioToMonoWav(
                                inputFile = mp3,
                                outputWav = wav,
                                targetSampleRate = 24_000,
                                allowEmptySilenceFallback = false
                            )
                            val pcm = AudioPcmDsp.readWavMono(wav)
                            val trimmed = AudioPcmDsp.trimLongSilences(pcm.samples, pcm.sampleRate, minSilenceMs = 900, keepSilenceMs = 250)
                            check(trimmed.isNotEmpty() && AudioPcmDsp.computeRms(trimmed) > 1e-4) {
                                "EdgeTTS decoded silent WAV for line #${seg.orderIndex + 1}"
                            }
                            HttpClientProvider.writeToFileAtomically(wav) { tmp ->
                                AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, tmp)
                            }
                        } finally {
                            runCatching { mp3.delete() }
                        }
                    },
                    geminiSynthFn = { seg, geminiVoice, wav ->
                        GeminiTtsClient.synthesizeToWav(
                            text = seg.burmeseText,
                            voiceName = geminiVoice,
                            settings = settings,
                            outputWav = wav
                        )
                    },
                    naraSynthFn = { seg, naraVoice, wav ->
                        val client = lazyNara.value
                        val speed = (1.0f + (config.ttsRatePercent / 100f)).coerceIn(0.75f, 1.35f)
                        if (!client.isVoiceInstalled(naraVoice)) {
                            client.ensureModelDownloaded(naraVoice)
                        }
                        client.synthesizeToWav(
                            text = seg.burmeseText,
                            voiceKey = naraVoice,
                            speed = speed,
                            outWavFile = wav
                        )
                    },
                    onSegmentReady = onSegmentReady,
                    onProgress = onProgress,
                    edgeGate = edgeGate
                )
            } finally {
                if (lazyNara.isInitialized()) {
                    runCatching { lazyNara.value.release() }
                }
            }
        }

        val naraClient = if (activeEngine == TtsEngineType.NARA_OFFLINE) NaraTtsClient(context) else null
        try {
            val updated = allSegments.toMutableList()
            for ((step, idx) in activeIndices.withIndex()) {
                TaskPauseController.awaitIfPaused()
                val seg = updated[idx]
                val rawVoice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }
                val voice = resolveVoiceForEngine(activeEngine, rawVoice, seg.speakerGender)

                val reused = findReusableReadySegment(
                    seg = seg,
                    ttsDir = ttsDir,
                    primaryEngine = activeEngine,
                    primaryVoice = voice,
                    ratePercent = config.ttsRatePercent,
                    pitchHz = config.ttsPitchHz,
                    flowMode = SynthesisFlowMode.CLASSIC
                )
                if (reused != null) {
                    updated[idx] = reused
                    if (seg.ttsAudioPath != reused.ttsAudioPath || seg.ttsDurationMs != reused.ttsDurationMs) {
                        onSegmentReady(reused)
                    }
                    onProgress("Resumed cached ${step + 1}/${activeIndices.size}...", ((step + 1) * 100) / activeIndices.size.coerceAtLeast(1))
                    continue
                }

                var wavFile = cacheFileFor(
                    ttsDir = ttsDir,
                    engine = activeEngine,
                    seg = seg,
                    voice = voice,
                    ratePercent = config.ttsRatePercent,
                    pitchHz = config.ttsPitchHz,
                    flowMode = SynthesisFlowMode.CLASSIC
                )
                onProgress("TTS ${step + 1}/${activeIndices.size} (${activeEngine.label})...", ((step + 1) * 100) / activeIndices.size.coerceAtLeast(1))

                try {
                    when (activeEngine) {
                        TtsEngineType.EDGE_TTS -> {
                            val mp3 = File(ttsDir, "${wavFile.nameWithoutExtension}.mp3")
                            try {
                                EdgeTtsClient.synthesizeToMp3(
                                    text = seg.burmeseText,
                                    voiceName = voice,
                                    ratePercent = config.ttsRatePercent,
                                    pitchHz = config.ttsPitchHz,
                                    enableWordBoundary = false,
                                    outputFile = mp3
                                )
                                AudioExtractor.decodeAudioToMonoWav(
                                    inputFile = mp3,
                                    outputWav = wavFile,
                                    targetSampleRate = 24_000,
                                    allowEmptySilenceFallback = false
                                )
                                val pcm = AudioPcmDsp.readWavMono(wavFile)
                                val trimmed = AudioPcmDsp.trimLongSilences(pcm.samples, pcm.sampleRate, minSilenceMs = 900, keepSilenceMs = 250)
                                check(trimmed.isNotEmpty() && AudioPcmDsp.computeRms(trimmed) > 1e-4) {
                                    "EdgeTTS decoded silent WAV for line #${seg.orderIndex + 1}"
                                }
                                HttpClientProvider.writeToFileAtomically(wavFile) { tmp ->
                                    AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, tmp)
                                }
                            } finally {
                                runCatching { mp3.delete() }
                            }
                        }
                        TtsEngineType.GEMINI_TTS -> {
                            GeminiTtsClient.synthesizeToWav(
                                text = seg.burmeseText,
                                voiceName = voice,
                                settings = settings,
                                outputWav = wavFile
                            )
                        }
                        TtsEngineType.NARA_OFFLINE -> {
                            val client = naraClient ?: NaraTtsClient(context)
                            val speed = (1.0f + (config.ttsRatePercent / 100f)).coerceIn(0.75f, 1.35f)
                            // Voice lock: exact selected Nara voice; download it if missing.
                            if (!client.isVoiceInstalled(voice)) {
                                client.ensureModelDownloaded(voice)
                            }
                            val resolvedKey = voice
                            client.synthesizeToWav(
                                text = seg.burmeseText,
                                voiceKey = resolvedKey,
                                speed = speed,
                                outWavFile = wavFile
                            )
                        }
                        TtsEngineType.VOXCPM2 -> {
                            val profile = voiceProfiles.firstOrNull { it.voiceCode == rawVoice || it.id == rawVoice }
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
                    // Voice lock: stop here; finished segments are saved, resume retries this one.
                    throw IllegalStateException(
                        "${activeEngine.label} TTS မအောင်မြင်ပါ (line #${seg.orderIndex + 1}): ${err.message} — " +
                            "engine/voice မပြောင်းပါ။ ပြီးပြီးသားတွေ သိမ်းထားပါတယ်၊ ပြန်နှိပ်ရင် ဒီနေရာက ဆက်လုပ်ပါမည်။",
                        err
                    )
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
        } finally {
            runCatching { naraClient?.release() }
        }
    }

    internal suspend fun synthesizeParallelClassicInternal(
        ttsDir: File,
        initialEngine: TtsEngineType,
        allSegments: List<SegmentEntity>,
        activeIndices: List<Int>,
        config: RenderConfigEntity,
        settings: AppSettings,
        workers: Int,
        installedNaraVoicesProvider: () -> Set<String> = { emptySet() },
        edgeSynthFn: suspend (seg: SegmentEntity, voice: String, mp3File: File, wavFile: File) -> Unit,
        geminiSynthFn: suspend (seg: SegmentEntity, geminiVoice: String, wavFile: File) -> Unit,
        naraSynthFn: suspend (seg: SegmentEntity, naraVoice: String, wavFile: File) -> Unit,
        onSegmentReady: suspend (SegmentEntity) -> Unit,
        onProgress: (String, Int) -> Unit,
        edgeGate: AdaptiveConcurrencyGate = AdaptiveConcurrencyGate(maxLimit = workers)
    ): List<SegmentEntity> = supervisorScope {
        val total = activeIndices.size
        val doneCount = AtomicInteger(0)
        val geminiSem = Semaphore(workers.coerceAtLeast(1))
        onProgress("TTS (${initialEngine.label} · ${workers}x parallel)...", 2)

        suspend fun runOne(idx: Int): Pair<Int, SegmentEntity> {
                val runBlock: suspend () -> Pair<Int, SegmentEntity> = block@{
                    TaskPauseController.awaitIfPaused()
                    val seg = allSegments[idx]
                    val rawVoice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }
                    val segEngine = initialEngine
                    val resolvedVoice = resolveVoiceForEngine(segEngine, rawVoice, seg.speakerGender)

                    val reused = findReusableReadySegment(
                        seg = seg,
                        ttsDir = ttsDir,
                        primaryEngine = segEngine,
                        primaryVoice = resolvedVoice,
                        ratePercent = config.ttsRatePercent,
                        pitchHz = config.ttsPitchHz,
                        flowMode = SynthesisFlowMode.CLASSIC
                    )
                    if (reused != null) {
                        onSegmentReady(reused)
                        val done = doneCount.incrementAndGet()
                        onProgress("TTS $done/$total (cached)...", (done * 100) / total.coerceAtLeast(1))
                        return@block idx to reused
                    }

                    val wavFile = cacheFileFor(
                        ttsDir = ttsDir,
                        engine = segEngine,
                        seg = seg,
                        voice = resolvedVoice,
                        ratePercent = config.ttsRatePercent,
                        pitchHz = config.ttsPitchHz,
                        flowMode = SynthesisFlowMode.CLASSIC
                    )

                    try {
                        when (segEngine) {
                            TtsEngineType.EDGE_TTS -> {
                                val mp3 = File(ttsDir, "${wavFile.nameWithoutExtension}.mp3")
                                edgeSynthFn(seg, resolvedVoice, mp3, wavFile)
                                edgeGate.onSuccess()
                            }
                            TtsEngineType.GEMINI_TTS -> {
                                geminiSynthFn(seg, resolvedVoice, wavFile)
                            }
                            TtsEngineType.NARA_OFFLINE -> {
                                naraSynthFn(seg, resolvedVoice, wavFile)
                            }
                            else -> error("Unsupported parallel classic engine: $segEngine")
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        // Voice lock: no engine switch; failed-only retry pass handles this segment.
                        if (segEngine == TtsEngineType.EDGE_TTS) {
                            runCatching { edgeGate.onTransientFailure() }
                        }
                        throw err
                    }

                    val durMs = AudioPcmDsp.readWavDurationMs(wavFile)
                    val readySeg = seg.copy(
                        ttsAudioPath = wavFile.absolutePath,
                        ttsDurationMs = durMs,
                        status = SegmentStatus.TTS_READY.name
                    )
                    onSegmentReady(readySeg)
                    val done = doneCount.incrementAndGet()
                    onProgress("TTS $done/$total (${segEngine.label})...", (done * 100) / total.coerceAtLeast(1))
                    idx to readySeg
                }

                return if (initialEngine == TtsEngineType.EDGE_TTS) {
                    edgeGate.withPermit { runBlock() }
                } else {
                    geminiSem.withPermit { runBlock() }
                }
        }
        val updated = allSegments.toMutableList()
        val firstPass = activeIndices.map { idx ->
            async {
                try { idx to Result.success(runOne(idx)) }
                catch (ce: CancellationException) { throw ce }
                catch (t: Throwable) { idx to Result.failure(t) }
            }
        }.awaitAll()
        val failedIdx = mutableListOf<Int>()
        var firstError: Throwable? = null
        for ((idx, res) in firstPass) {
            res.onSuccess { (i, seg) -> updated[i] = seg }
                .onFailure { failedIdx += idx; if (firstError == null) firstError = it }
        }
        if (failedIdx.isNotEmpty()) {
            DiagnosticsLogger.warn("TTS", "${initialEngine.label}: ${failedIdx.size} segment(s) failed; retrying failed only at 1x")
            var stillFailed: Throwable? = null
            for (idx in failedIdx) {
                try { val (i, seg) = runOne(idx); updated[i] = seg }
                catch (ce: CancellationException) { throw ce }
                catch (t: Throwable) { if (stillFailed == null) stillFailed = t }
            }
            if (stillFailed != null) {
                throw IllegalStateException(
                    "${initialEngine.label} TTS မအောင်မြင်ပါ: ${stillFailed.message} — engine/voice မပြောင်းပါ။ " +
                        "ပြီးပြီးသားတွေ သိမ်းထားပါတယ်၊ ပြန်နှိပ်ရင် ကျန်တာပဲ ဆက်လုပ်ပါမည်။", stillFailed
                )
            }
        }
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
    ): List<SegmentEntity> = supervisorScope {
        val total = activeIndices.size
        val completedCount = AtomicInteger(0)
        val sem = Semaphore(4)
        val quality = when {
            settings.voxCpmTimesteps <= 10 -> VoxCpmQuality.PREVIEW
            settings.voxCpmTimesteps >= 18 -> VoxCpmQuality.MAX
            else -> VoxCpmQuality.FINAL
        }
        onProgress("VoxCPM2 Fast GPU (4x parallel · 0/$total)...", 1)

        suspend fun runOne(idx: Int): Pair<Int, SegmentEntity> {
                return sem.withPermit {
                    TaskPauseController.awaitIfPaused()
                    val seg = allSegments[idx]
                    val voice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }
                    val reused = findReusableReadySegment(
                        seg = seg,
                        ttsDir = ttsDir,
                        primaryEngine = TtsEngineType.VOXCPM2,
                        primaryVoice = voice,
                        ratePercent = config.ttsRatePercent,
                        pitchHz = config.ttsPitchHz,
                        flowMode = SynthesisFlowMode.CLASSIC
                    )

                    val finalSeg = if (reused != null) {
                        reused
                    } else {
                        val wavFile = cacheFileFor(
                            ttsDir = ttsDir,
                            engine = TtsEngineType.VOXCPM2,
                            seg = seg,
                            voice = voice,
                            ratePercent = config.ttsRatePercent,
                            pitchHz = config.ttsPitchHz,
                            flowMode = SynthesisFlowMode.CLASSIC
                        )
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
        val updated = allSegments.toMutableList()
        val firstPass = activeIndices.map { idx ->
            async {
                try { idx to Result.success(runOne(idx)) }
                catch (ce: CancellationException) { throw ce }
                catch (t: Throwable) { idx to Result.failure(t) }
            }
        }.awaitAll()
        val failedIdx = mutableListOf<Int>()
        for ((idx, res) in firstPass) {
            res.onSuccess { (i, seg) -> updated[i] = seg }.onFailure { failedIdx += idx }
        }
        if (failedIdx.isNotEmpty()) {
            DiagnosticsLogger.warn("TTS", "VoxCPM2: ${failedIdx.size} segment(s) failed; retrying failed only at 1x")
            var stillFailed: Throwable? = null
            for (idx in failedIdx) {
                try { val (i, seg) = runOne(idx); updated[i] = seg }
                catch (ce: CancellationException) { throw ce }
                catch (t: Throwable) { if (stillFailed == null) stillFailed = t }
            }
            if (stillFailed != null) {
                throw IllegalStateException(
                    "VoxCPM2 TTS မအောင်မြင်ပါ: ${stillFailed.message} — engine မပြောင်းပါ။ " +
                        "ပြီးပြီးသားတွေ သိမ်းထားပါတယ်၊ ပြန်နှိပ်ရင် ကျန်တာပဲ ဆက်လုပ်ပါမည်။", stillFailed
                )
            }
        }
        onProgress("TTS Ready ($total/$total)", 100)
        updated
    }
}
