package com.jirocap.app.engine.ai

import android.util.Base64
import com.google.gson.JsonParser
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioPcmDsp
import kotlinx.coroutines.Dispatchers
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

/**
 * Studio 99 Dubbing Studio Engine:
 * - Audio voice-timbre & resonance gender diarization (chunked for long movies >16MB).
 * - Strict Burmese gender/relationship pronoun dialogue translation + targeted pronoun repair.
 * - Multi-speaker Cast Voice Mapping filtered by active TTS engine with single-voice override option.
 */
object DubbingStudioEngine {

    private const val MAX_INLINE_AUDIO_BYTES = 14_000_000L
    private const val AUDIO_WINDOW_MS = 300_000L // 5-minute windows (~9.6MB at 16kHz mono WAV)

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
            appendLine("- Judge the voice itself (timbre, resonance), not pitch alone: a man shouting, screaming, begging or crying is still male; a woman with a low voice is still female.")
            appendLine("- Use the story to help (names, 'I am your son', 'Mom', who answers whom), but the voice you hear decides.")
            appendLine("- If no clear voice is heard in that time range, or you cannot tell, answer 'unsure'.")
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
        val rootEl = runCatching { JsonParser.parseString(cleaned) }.getOrNull()
        val root = rootEl?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList<CastCharacter>() to emptyMap()
        val lineMap = LinkedHashMap<Int, DiarizedSpeakerLine>()
        val speakerGenders = LinkedHashMap<String, String>()
        root.get("lines")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            val idRaw = o.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val id = idRaw.trim().toIntOrNull() ?: return@forEach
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
        previousSpeakers: List<String> = emptyList()
    ): Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> = withContext(Dispatchers.IO) {
        if (segments.isEmpty()) return@withContext emptyList<CastCharacter>() to emptyMap()

        // If full audio WAV exceeds 14 MB, slice into 5-minute WAV windows so Gemini still hears timbre!
        if (audioChunkFile != null && audioChunkFile.exists() && audioChunkFile.length() > MAX_INLINE_AUDIO_BYTES &&
            audioChunkFile.extension.equals("wav", ignoreCase = true)
        ) {
            val allLines = LinkedHashMap<Int, DiarizedSpeakerLine>()
            val castById = LinkedHashMap<String, CastCharacter>()
            val knownSpeakers = previousSpeakers.toMutableList()
            val maxEndMs = segments.maxOf { it.endMs }.coerceAtLeast(AUDIO_WINDOW_MS)
            var winStart = 0L
            var winIdx = 0
            while (winStart < maxEndMs) {
                val winEnd = winStart + AUDIO_WINDOW_MS
                val winSegs = segments.filter { it.startMs in winStart until winEnd }
                if (winSegs.isNotEmpty()) {
                    val tempWav = File(audioChunkFile.parentFile, ".diarize_win_${winIdx++}.wav")
                    try {
                        AudioPcmDsp.sliceWavFileMono(audioChunkFile, winStart, winEnd, tempWav)
                        val media = if (tempWav.exists() && tempWav.length() in 1L..MAX_INLINE_AUDIO_BYTES) {
                            listOf(InlineMediaPart("audio/wav", Base64.encodeToString(tempWav.readBytes(), Base64.NO_WRAP)))
                        } else emptyList()
                        val prompt = buildTimbreDiarizationPrompt(winSegs, knownSpeakers, hasAudio = media.isNotEmpty(), windowOffsetMs = winStart)
                        val raw = LlmTranslationEngine.generateText(prompt, settings, mediaParts = media, requireGemini = media.isNotEmpty())
                        val (winCast, winMap) = parseDiarizationJson(raw)
                        allLines.putAll(winMap)
                        winCast.forEach { c ->
                            if (!castById.containsKey(c.castId) || castById[c.castId]?.gender == "unsure") {
                                castById[c.castId] = c
                            }
                            if (c.castId !in knownSpeakers) knownSpeakers += c.castId
                        }
                    } finally {
                        runCatching { tempWav.delete() }
                    }
                }
                winStart = winEnd
            }
            return@withContext castById.values.toList() to allLines
        }

        val media = if (audioChunkFile != null && audioChunkFile.exists() && audioChunkFile.length() in 1L..MAX_INLINE_AUDIO_BYTES) {
            val mime = if (audioChunkFile.extension.equals("mp3", true)) "audio/mp3" else "audio/wav"
            listOf(InlineMediaPart(mime, Base64.encodeToString(audioChunkFile.readBytes(), Base64.NO_WRAP)))
        } else {
            emptyList()
        }
        val prompt = buildTimbreDiarizationPrompt(segments, previousSpeakers, hasAudio = media.isNotEmpty())
        val raw = LlmTranslationEngine.generateText(prompt, settings, mediaParts = media, requireGemini = media.isNotEmpty())
        parseDiarizationJson(raw)
    }

    fun assignCastVoices(
        segments: List<SegmentEntity>,
        cast: List<CastCharacter>,
        availableVoices: List<VoiceProfileEntity>,
        unsureFallbackVoiceId: String,
        splitVoices: Boolean = true,
        singleVoiceId: String = unsureFallbackVoiceId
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

        val maleVoices = availableVoices.filter { it.gender.equals("male", true) }
            .ifEmpty { availableVoices }
        val femaleVoices = availableVoices.filter { it.gender.equals("female", true) }
            .ifEmpty { availableVoices }
        var maleIdx = 0
        var femaleIdx = 0
        val voiceMap = LinkedHashMap<String, String>()

        cast.forEach { c ->
            val gender = normalizeGender(c.gender)
            val picked = when (gender) {
                "male" -> maleVoices.getOrNull(maleIdx++ % maleVoices.size.coerceAtLeast(1))?.voiceCode ?: safeFallback
                "female" -> femaleVoices.getOrNull(femaleIdx++ % femaleVoices.size.coerceAtLeast(1))?.voiceCode ?: safeFallback
                else -> safeFallback
            }
            voiceMap[c.castId] = picked
        }

        val updated = segments.map { seg ->
            val voice = voiceMap[seg.speakerId] ?: when (normalizeGender(seg.speakerGender)) {
                "male" -> maleVoices.firstOrNull()?.voiceCode ?: safeFallback
                "female" -> femaleVoices.firstOrNull()?.voiceCode ?: safeFallback
                else -> safeFallback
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
