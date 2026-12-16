package com.jirocap.app.engine.ai

import com.google.gson.Gson
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioPcmDsp
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

data class DiarizedSpeakerLine(
    val orderIndex: Int,
    val speakerLabel: String,
    val gender: String
)

data class DubbingCastResult(
    val updatedSegments: List<SegmentEntity>,
    val castCharacters: List<CastCharacter>,
    val speakerVoiceMap: Map<String, String>
)

private data class DiarizeWindowCheckpoint(
    val cast: List<CastCharacter> = emptyList(),
    val lines: List<DiarizedSpeakerLine> = emptyList()
)

/**
 * Studio 99 Dubbing Studio Engine:
 * - Audio voice-timbre & resonance gender diarization with bounded <=3.5MB / 105s windows
 *   to eliminate JVM heap OOM spikes and per-window atomic disk checkpoints for clean resume.
 * - Strict Burmese gender/relationship pronoun dialogue translation + targeted pronoun repair.
 * - Multi-speaker Cast Voice Mapping filtered by active TTS engine with single-voice override option.
 */
object DubbingStudioEngine {
    private val gson = Gson()
    internal const val MAX_INLINE_AUDIO_BYTES = 3_500_000L
    internal const val AUDIO_WINDOW_MS = 105_000L // ~105s @ 16kHz mono WAV ≈ 3.36 MB (Base64 + JSON < ~15 MB heap)

    fun buildTimbreDiarizationPrompt(
        segments: List<SegmentEntity>,
        previousSpeakers: List<String>,
        hasAudio: Boolean,
        windowOffsetMs: Long = 0L
    ): String = buildString {
        if (hasAudio) {
            appendLine("You hear the original soundtrack of part of a video (it may contain music and sound effects).")
            appendLine("Below are the spoken lines in this audio: each has an id, its time range from the start of THIS audio, and its words (speech recognition, may be imperfect).")
            appendLine("For each line decide who says it and whether that VOICE is male or female.")
            appendLine("- Listen carefully for speaker changes between lines (turn-taking, questions/answers, pitch & vocal resonance). Do NOT merge different characters into a single 'Speaker 1'.")
            appendLine("- Judge the voice itself (timbre, resonance), not pitch alone: a man shouting, screaming, begging or crying is still male; a woman with a low voice is still female.")
            appendLine("- Use the story to help (names, 'I am your son', 'Mom', who answers whom), but the voice you hear decides.")
            appendLine("- Only answer 'unsure' if no clear voice is audible; prefer 'male' or 'female' whenever discernible.")
        } else {
            appendLine("Analyze the chronological spoken lines below and assign consistent speaker names/roles and gender ('male' | 'female' | 'unsure').")
        }
        if (previousSpeakers.isNotEmpty()) {
            appendLine("Speakers met earlier in this video: ${previousSpeakers.joinToString(", ")}")
        }
        appendLine("""Return only JSON: {"lines": [{"id": "0", "speaker": "short name or role", "gender": "male" | "female" | "unsure"}]} with every id below exactly once.""")
        appendLine("LINES:")
        segments.forEach { seg ->
            val relStart = (seg.startMs - windowOffsetMs).coerceAtLeast(0L)
            val relEnd = (seg.endMs - windowOffsetMs).coerceAtLeast(relStart + 100L)
            val sSec = String.format("%.2f", relStart / 1000.0)
            val eSec = String.format("%.2f", relEnd / 1000.0)
            appendLine("[${seg.orderIndex}] (${sSec}s-${eSec}s): ${seg.originalText.replace('\n', ' ').trim()}")
        }
    }

    fun buildDubbingPronounRepairPrompt(
        flaggedLines: List<Pair<SegmentEntity, List<String>>>,
        outputLanguage: String = "Burmese"
    ): String = buildString {
        appendLine("Fix ONLY the gender/pronoun violations in these $outputLanguage dubbing dialogue lines.")
        appendLine("- Male speakers MUST use male forms (ကျွန်တော်, ငါ, ခင်ဗျား, မင်း, ဗျ) and NEVER ကျွန်မ/ရှင်/ရှင့်.")
        appendLine("- Female speakers MUST use female forms (ကျွန်မ, ငါ, ရှင်, နင်) and NEVER ကျွန်တော်/ခင်ဗျား/ဗျ.")
        appendLine("Keep the exact original meaning and tight dubbing duration.")
        flaggedLines.forEach { (seg, reasons) ->
            appendLine("[${seg.orderIndex}] (${seg.speakerId}, gender=${seg.speakerGender}) ISSUE=${reasons.joinToString()} | ORIGINAL='${seg.originalText}' | DRAFT='${seg.burmeseText}'")
        }
        appendLine("""Return ONLY JSON: {"items":[{"id":0,"text":"..."}]}""")
    }

    fun parseDiarizationJson(rawJson: String): Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawJson)
        val rootEl = LlmTranslationEngine.parseJsonLenient(cleaned)
        val root = rootEl?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList<CastCharacter>() to emptyMap()
        val lineMap = LinkedHashMap<Int, DiarizedSpeakerLine>()
        val speakerGenders = LinkedHashMap<String, String>()
        root.get("lines")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            val idRaw = o.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val id = idRaw.trim().removeSurrounding("[", "]").toIntOrNull()
                ?: idRaw.trim().toDoubleOrNull()?.toInt()
                ?: return@forEach
            val speaker = o.get("speaker")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                .ifBlank { "Speaker 1" }
            val gender = normalizeGender(o.get("gender")?.takeIf { it.isJsonPrimitive }?.asString)
            lineMap[id] = DiarizedSpeakerLine(id, speaker, gender)
            if (!speakerGenders.containsKey(speaker) || speakerGenders[speaker] == "unsure") {
                speakerGenders[speaker] = gender
            }
        }
        val cast = speakerGenders.entries.map { (spk, gender) ->
            CastCharacter(castId = spk, name = spk, nameMy = spk, gender = gender)
        }
        return cast to lineMap
    }

    suspend fun diarizeWithAudio(
        segments: List<SegmentEntity>,
        audioChunkFile: File?,
        settings: AppSettings,
        previousSpeakers: List<String> = emptyList(),
        workDir: File? = null
    ): Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> = withContext(Dispatchers.IO) {
        diarizeWithAudioInternal(
            segments = segments,
            audioChunkFile = audioChunkFile,
            settings = settings,
            previousSpeakers = previousSpeakers,
            workDir = workDir
        )
    }

    internal suspend fun diarizeWithAudioInternal(
        segments: List<SegmentEntity>,
        audioChunkFile: File?,
        settings: AppSettings,
        previousSpeakers: List<String> = emptyList(),
        workDir: File? = null,
        generateTextFn: suspend (prompt: String, settings: AppSettings, mediaParts: List<InlineMediaPart>) -> String = { p, s, m ->
            LlmTranslationEngine.generateText(p, s, mediaParts = m, requireGemini = m.isNotEmpty())
        }
    ): Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> {
        if (segments.isEmpty()) return emptyList<CastCharacter>() to emptyMap()

        val ckptDir = (workDir ?: audioChunkFile?.parentFile)?.let { File(it, ".diarize_ckpt").apply { mkdirs() } }
        val scopeSig = "${segments.size}_${segments.first().orderIndex}_${segments.last().orderIndex}_${audioChunkFile?.length() ?: 0L}"
            .hashCode().toUInt().toString(16)

        val isWav = audioChunkFile != null && audioChunkFile.exists() && audioChunkFile.extension.equals("wav", ignoreCase = true)
        val wavDurationMs = if (isWav) AudioPcmDsp.readWavDurationMs(audioChunkFile!!) else 0L
        val needsWindowing = isWav && (audioChunkFile!!.length() > MAX_INLINE_AUDIO_BYTES || wavDurationMs > AUDIO_WINDOW_MS)

        if (needsWindowing) {
            val allLines = LinkedHashMap<Int, DiarizedSpeakerLine>()
            val castById = LinkedHashMap<String, CastCharacter>()
            val knownSpeakers = previousSpeakers.toMutableList()
            val minStartMs = segments.minOf { it.startMs }.coerceAtLeast(0L)
            val maxEndMs = maxOf(segments.maxOf { it.endMs }, minStartMs + AUDIO_WINDOW_MS)
            val baseOffsetMs = if (wavDurationMs > 0L && minStartMs >= wavDurationMs) minStartMs else 0L
            var winStart = minStartMs
            var winIdx = 0
            val createdCkpts = mutableListOf<File>()

            while (winStart < maxEndMs) {
                currentCoroutineContext().ensureActive()
                TaskPauseController.awaitIfPaused()
                val winEnd = winStart + AUDIO_WINDOW_MS
                val winSegs = segments.filter { it.startMs in winStart until winEnd }
                if (winSegs.isNotEmpty()) {
                    val ckptFile = ckptDir?.let { File(it, "w_${scopeSig}_$winIdx.json") }
                    val cached = ckptFile?.let(::loadWindowCheckpoint)
                    val (winCast, winMap) = if (cached != null && cached.lines.isNotEmpty()) {
                        cached.cast to cached.lines.associateBy { it.orderIndex }
                    } else {
                        val tempWav = File(audioChunkFile!!.parentFile, ".diarize_win_${winIdx}.wav")
                        try {
                            val sliceStart = (winStart - baseOffsetMs).coerceAtLeast(0L)
                            val sliceEnd = (winEnd - baseOffsetMs).coerceAtLeast(sliceStart + 1_000L)
                            HttpClientProvider.writeToFileAtomically(tempWav) { tmp ->
                                AudioPcmDsp.sliceWavFileMono(audioChunkFile, sliceStart, sliceEnd, tmp)
                            }
                            runSingleDiarizeCallWithRetry(
                                segments = winSegs,
                                audioFile = tempWav.takeIf { it.exists() && it.length() in 100L..MAX_INLINE_AUDIO_BYTES },
                                previousSpeakers = knownSpeakers,
                                windowOffsetMs = winStart,
                                settings = settings,
                                generateTextFn = generateTextFn
                            )
                        } finally {
                            runCatching { tempWav.delete() }
                        }.also { (c, m) ->
                            if (ckptFile != null && m.isNotEmpty()) {
                                saveWindowCheckpoint(ckptFile, DiarizeWindowCheckpoint(c, m.values.toList()))
                                createdCkpts += ckptFile
                            }
                        }
                    }

                    allLines.putAll(winMap)
                    winCast.forEach { c ->
                        if (!castById.containsKey(c.castId) || castById[c.castId]?.gender == "unsure") {
                            castById[c.castId] = c
                        }
                        if (c.castId !in knownSpeakers) knownSpeakers += c.castId
                    }
                    winIdx++
                }
                winStart = winEnd
            }

            // Clean up window checkpoints after full diarization succeeds
            createdCkpts.forEach { runCatching { it.delete() } }
            return castById.values.toList() to allLines
        }

        val boundedFile = audioChunkFile?.takeIf { it.exists() && it.length() in 1L..MAX_INLINE_AUDIO_BYTES }
        return runSingleDiarizeCallWithRetry(
            segments = segments,
            audioFile = boundedFile,
            previousSpeakers = previousSpeakers,
            windowOffsetMs = 0L,
            settings = settings,
            generateTextFn = generateTextFn
        )
    }

    private suspend fun runSingleDiarizeCallWithRetry(
        segments: List<SegmentEntity>,
        audioFile: File?,
        previousSpeakers: List<String>,
        windowOffsetMs: Long,
        settings: AppSettings,
        generateTextFn: suspend (String, AppSettings, List<InlineMediaPart>) -> String
    ): Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> {
        val prompt = buildTimbreDiarizationPrompt(
            segments = segments,
            previousSpeakers = previousSpeakers,
            hasAudio = audioFile != null,
            windowOffsetMs = windowOffsetMs
        )
        var lastResult: Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> = emptyList<CastCharacter>() to emptyMap()
        repeat(2) { attempt ->
            // Scope Base64 media strictly inside this attempt so heap is freed immediately after the call
            val raw = run {
                val media = if (audioFile != null && audioFile.exists() && audioFile.length() in 1L..MAX_INLINE_AUDIO_BYTES) {
                    val mime = when (audioFile.extension.lowercase()) {
                        "mp3" -> "audio/mp3"
                        "m4a", "mp4" -> "audio/mp4"
                        else -> "audio/wav"
                    }
                    listOf(InlineMediaPart(mime, HttpClientProvider.encodeBase64(audioFile.readBytes())))
                } else emptyList()
                generateTextFn(prompt, settings, media)
            }
            val parsed = parseDiarizationJson(raw)
            lastResult = parsed
            if (parsed.second.isNotEmpty()) return parsed
            if (attempt == 0) {
                DiagnosticsLogger.warn("Dubbing", "Empty diarization JSON on attempt 1, retrying window...")
            }
        }
        return lastResult
    }

    private fun saveWindowCheckpoint(file: File, ckpt: DiarizeWindowCheckpoint) {
        runCatching {
            HttpClientProvider.writeBytesAtomically(file, gson.toJson(ckpt).toByteArray(Charsets.UTF_8))
        }
    }

    private fun loadWindowCheckpoint(file: File): DiarizeWindowCheckpoint? {
        if (!file.exists() || file.length() < 4L) return null
        return runCatching {
            gson.fromJson(file.readText(Charsets.UTF_8), DiarizeWindowCheckpoint::class.java)
        }.getOrNull()
    }

    fun resolvePreferredGenderVoices(
        availableVoices: List<VoiceProfileEntity>,
        preferredMaleVoiceId: String = "",
        preferredFemaleVoiceId: String = "",
        unsureFallbackVoiceId: String = ""
    ): Pair<String, String> {
        val safeFallback = availableVoices.firstOrNull { it.voiceCode == unsureFallbackVoiceId }?.voiceCode
            ?: availableVoices.firstOrNull()?.voiceCode
            ?: unsureFallbackVoiceId
        val maleVoices = availableVoices.filter { it.gender.equals("male", true) }.ifEmpty { availableVoices }
        val femaleVoices = availableVoices.filter { it.gender.equals("female", true) }.ifEmpty { availableVoices }

        val chosenMale = preferredMaleVoiceId.takeIf { id ->
            id.isNotBlank() && availableVoices.any { it.voiceCode == id }
        } ?: maleVoices.firstOrNull {
            it.voiceCode.startsWith("my-MM-", true) || it.voiceCode in setOf("ko-banyar", "htet-myat", "Puck", "Charon")
        }?.voiceCode ?: maleVoices.firstOrNull()?.voiceCode ?: safeFallback

        val chosenFemale = preferredFemaleVoiceId.takeIf { id ->
            id.isNotBlank() && availableVoices.any { it.voiceCode == id }
        } ?: femaleVoices.firstOrNull {
            it.voiceCode.startsWith("my-MM-", true) || it.voiceCode in setOf("shoon", "thazin", "Kore", "Aoede")
        }?.voiceCode ?: femaleVoices.firstOrNull()?.voiceCode ?: safeFallback

        return chosenMale to chosenFemale
    }

    fun assignCastVoices(
        segments: List<SegmentEntity>,
        cast: List<CastCharacter>,
        availableVoices: List<VoiceProfileEntity>,
        unsureFallbackVoiceId: String,
        splitVoices: Boolean = true,
        singleVoiceId: String = unsureFallbackVoiceId,
        preferredMaleVoiceId: String = "",
        preferredFemaleVoiceId: String = ""
    ): DubbingCastResult {
        val safeFallback = availableVoices.firstOrNull { it.voiceCode == unsureFallbackVoiceId }?.voiceCode
            ?: availableVoices.firstOrNull()?.voiceCode
            ?: unsureFallbackVoiceId
        val safeSingle = availableVoices.firstOrNull { it.voiceCode == singleVoiceId }?.voiceCode
            ?: safeFallback

        if (!splitVoices) {
            val voiceMap = cast.associate { it.castId to safeSingle }
            val updated = segments.map { it.copy(assignedVoiceId = safeSingle) }
            return DubbingCastResult(updated, cast, voiceMap)
        }

        val (resolvedMale, resolvedFemale) = resolvePreferredGenderVoices(
            availableVoices = availableVoices,
            preferredMaleVoiceId = preferredMaleVoiceId,
            preferredFemaleVoiceId = preferredFemaleVoiceId,
            unsureFallbackVoiceId = safeFallback
        )
        val voiceMap = LinkedHashMap<String, String>()

        cast.forEach { c ->
            val gender = normalizeGender(c.gender)
            val picked = when (gender) {
                "male" -> resolvedMale
                "female" -> resolvedFemale
                else -> safeFallback
            }
            voiceMap[c.castId] = picked
        }

        val updated = segments.map { seg ->
            val segGender = normalizeGender(seg.speakerGender)
            val voice = when (segGender) {
                "male" -> resolvedMale
                "female" -> resolvedFemale
                else -> voiceMap[seg.speakerId] ?: safeFallback
            }
            seg.copy(assignedVoiceId = voice)
        }
        return DubbingCastResult(updated, cast, voiceMap)
    }

    private fun normalizeGender(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "male", "m", "man", "boy", "ကျား" -> "male"
        "female", "f", "woman", "girl", "မ" -> "female"
        else -> "unsure"
    }
}
