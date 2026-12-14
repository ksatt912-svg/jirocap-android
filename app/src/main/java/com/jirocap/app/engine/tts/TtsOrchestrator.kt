package com.jirocap.app.engine.tts

import android.content.Context
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.local.SynthesisFlowMode
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.engine.audio.AudioPcmDsp
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import java.io.File

/**
 * Orchestrates JiroCap's 4 TTS engines (EdgeTTS, Nara Offline, Gemini TTS, VoxCPM2 — zero ElevenLabs).
 * Enforces Flow mode strictly on EdgeTTS (auto-Classic otherwise) and auto-falls back from EdgeTTS 403 -> Gemini TTS.
 */
object TtsOrchestrator {

    fun resolveEffectiveFlowMode(
        engine: TtsEngineType,
        requested: SynthesisFlowMode
    ): SynthesisFlowMode = if (engine == TtsEngineType.EDGE_TTS && requested == SynthesisFlowMode.FLOW) {
        SynthesisFlowMode.FLOW
    } else {
        SynthesisFlowMode.CLASSIC
    }

    fun isEdgeBlocked403(error: Throwable): Boolean {
        val msg = error.message.orEmpty()
        return msg.contains("403") || msg.contains("Forbidden", ignoreCase = true)
    }

    fun defaultVoiceCatalog(): List<VoiceProfileEntity> = listOf(
        VoiceProfileEntity("edge_nilar", TtsEngineType.EDGE_TTS.id, "Nilar (Female MM)", "female", "my-MM-NilarNeural", isDownloaded = true),
        VoiceProfileEntity("edge_thiha", TtsEngineType.EDGE_TTS.id, "Thiha (Male MM)", "male", "my-MM-ThihaNeural", isDownloaded = true),
        VoiceProfileEntity("nara_default", TtsEngineType.NARA_OFFLINE.id, "Nara Offline (MM)", "female", "nara_mini", isDownloaded = false),
        VoiceProfileEntity("gemini_kore", TtsEngineType.GEMINI_TTS.id, "Gemini Kore (Female)", "female", "Kore", isDownloaded = true),
        VoiceProfileEntity("gemini_puck", TtsEngineType.GEMINI_TTS.id, "Gemini Puck (Male)", "male", "Puck", isDownloaded = true),
        VoiceProfileEntity("gemini_charon", TtsEngineType.GEMINI_TTS.id, "Gemini Charon (Deep Male)", "male", "Charon", isDownloaded = true),
        VoiceProfileEntity("gemini_aoede", TtsEngineType.GEMINI_TTS.id, "Gemini Aoede (Warm Female)", "female", "Aoede", isDownloaded = true),
        VoiceProfileEntity("voxcpm_custom", TtsEngineType.VOXCPM2.id, "VoxCPM2 Custom Clone", "neutral", "voxcpm2_clone", isDownloaded = true)
    )

    suspend fun synthesizeProjectSegments(
        context: Context,
        projectDir: File,
        segments: List<SegmentEntity>,
        renderConfig: RenderConfigEntity,
        settings: AppSettings,
        voiceProfiles: List<VoiceProfileEntity>,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> {
        val ttsDir = File(projectDir, "tts").apply { mkdirs() }
        val engine = TtsEngineType.fromId(renderConfig.ttsEngineId)
        val flowMode = resolveEffectiveFlowMode(engine, SynthesisFlowMode.fromId(renderConfig.synthesisFlowModeId))
        val activeSegments = segments.filter { !it.isSkipped && it.burmeseText.isNotBlank() }
        if (activeSegments.isEmpty()) return segments

        // Flow Mode (EdgeTTS continuous group synthesis with WordBoundary slicing + silence trim)
        if (flowMode == SynthesisFlowMode.FLOW) {
            return runCatching {
                synthesizeEdgeFlowGroups(ttsDir, segments, activeSegments, renderConfig, onProgress)
            }.getOrElse { err ->
                if (isEdgeBlocked403(err) && settings.geminiKeyList().isNotEmpty()) {
                    DiagnosticsLogger.warn("TTS", "Edge TTS 403 in Flow mode -> falling back to Gemini TTS Classic")
                    synthesizeClassic(context, ttsDir, segments, renderConfig.copy(ttsEngineId = TtsEngineType.GEMINI_TTS.id), settings, voiceProfiles, onProgress)
                } else {
                    DiagnosticsLogger.warn("TTS", "Flow mode fallback to Classic: ${err.message}")
                    synthesizeClassic(context, ttsDir, segments, renderConfig, settings, voiceProfiles, onProgress)
                }
            }
        }

        return synthesizeClassic(context, ttsDir, segments, renderConfig, settings, voiceProfiles, onProgress)
    }

    private suspend fun synthesizeEdgeFlowGroups(
        ttsDir: File,
        allSegments: List<SegmentEntity>,
        activeSegments: List<SegmentEntity>,
        config: RenderConfigEntity,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> {
        val updatedById = allSegments.associateBy { it.id }.toMutableMap()
        val groups = activeSegments.chunked(6)
        var done = 0
        for ((gIdx, group) in groups.withIndex()) {
            TaskPauseController.awaitIfPaused()
            val allCached = group.all { seg ->
                val f = seg.ttsAudioPath?.let(::File)
                f != null && f.exists() && f.length() > 1000L && seg.ttsDurationMs > 0L
            }
            if (allCached) {
                done += group.size
                continue
            }
            onProgress("Flow TTS group ${gIdx + 1}/${groups.size}...", (done * 100) / activeSegments.size)
            val voice = group.first().assignedVoiceId.ifBlank { config.ttsVoiceId.ifBlank { "my-MM-NilarNeural" } }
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
                val outWav = File(ttsDir, "flow_line_${seg.orderIndex}.wav")
                AudioPcmDsp.writeWavMono(trimmed, pcm.sampleRate, outWav)
                val durMs = (trimmed.size * 1000L) / pcm.sampleRate.coerceAtLeast(1)
                updatedById[seg.id] = seg.copy(
                    ttsAudioPath = outWav.absolutePath,
                    ttsDurationMs = durMs,
                    status = SegmentStatus.TTS_READY.name
                )
            }
            done += group.size
        }
        onProgress("Flow TTS Complete", 100)
        return allSegments.map { updatedById[it.id] ?: it }
    }

    private suspend fun synthesizeClassic(
        context: Context,
        ttsDir: File,
        allSegments: List<SegmentEntity>,
        config: RenderConfigEntity,
        settings: AppSettings,
        voiceProfiles: List<VoiceProfileEntity>,
        onProgress: (String, Int) -> Unit
    ): List<SegmentEntity> {
        var activeEngine = TtsEngineType.fromId(config.ttsEngineId)
        val naraClient = if (activeEngine == TtsEngineType.NARA_OFFLINE) NaraTtsClient(context) else null
        val updated = allSegments.toMutableList()
        val activeIndices = allSegments.indices.filter { !allSegments[it].isSkipped && allSegments[it].burmeseText.isNotBlank() }

        for ((step, idx) in activeIndices.withIndex()) {
            TaskPauseController.awaitIfPaused()
            val seg = updated[idx]
            val existing = seg.ttsAudioPath?.let(::File)
            if (existing != null && existing.exists() && existing.length() > 1000L && seg.ttsDurationMs > 0L) {
                continue // Smart Cache: reuse existing TTS audio
            }
            onProgress("TTS ${step + 1}/${activeIndices.size} (${activeEngine.label})...", ((step + 1) * 100) / activeIndices.size.coerceAtLeast(1))
            val wavFile = File(ttsDir, "seg_${seg.orderIndex}.wav")
            val voice = seg.assignedVoiceId.ifBlank { config.ttsVoiceId }

            try {
                when (activeEngine) {
                    TtsEngineType.EDGE_TTS -> {
                        val mp3 = File(ttsDir, "seg_${seg.orderIndex}.mp3")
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
                        val geminiVoice = if (voice.startsWith("my-MM-")) "Kore" else voice.ifBlank { "Kore" }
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
                        client.synthesizeToWav(
                            text = seg.burmeseText,
                            voiceKey = voice.ifBlank { "nara_mini" },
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
            } catch (err: Throwable) {
                if (activeEngine == TtsEngineType.EDGE_TTS && isEdgeBlocked403(err) && settings.geminiKeyList().isNotEmpty()) {
                    DiagnosticsLogger.warn("TTS", "Edge TTS 403 blocked -> switching to Gemini TTS fallback")
                    activeEngine = TtsEngineType.GEMINI_TTS
                    GeminiTtsClient.synthesizeToWav(
                        text = seg.burmeseText,
                        voiceName = "Kore",
                        settings = settings,
                        outputWav = wavFile
                    )
                } else {
                    throw err
                }
            }

            val durMs = AudioPcmDsp.readWavDurationMs(wavFile)
            updated[idx] = seg.copy(
                ttsAudioPath = wavFile.absolutePath,
                ttsDurationMs = durMs,
                status = SegmentStatus.TTS_READY.name
            )
        }
        onProgress("TTS Ready", 100)
        return updated
    }
}
