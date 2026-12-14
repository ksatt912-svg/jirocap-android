package com.jirocap.app.engine.ai

import android.util.Base64
import com.google.gson.JsonParser
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.settings.AppSettings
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
 * - Audio voice-timbre & resonance gender diarization (not pitch alone).
 * - Strict Burmese gender/relationship pronoun dialogue translation (Rule 13).
 * - Multi-speaker Cast Voice Mapping with fallback voice for "unsure" speakers.
 */
object DubbingStudioEngine {

    fun buildTimbreDiarizationPrompt(
        segments: List<SegmentEntity>,
        previousSpeakers: List<String>,
        hasAudio: Boolean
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
            val sSec = String.format("%.2f", seg.startMs / 1000.0)
            val eSec = String.format("%.2f", seg.endMs / 1000.0)
            appendLine("[${seg.orderIndex}] (${sSec}s-${eSec}s): ${seg.originalText.replace('\n', ' ').trim()}")
        }
    }

    fun parseDiarizationJson(rawJson: String): Pair<List<CastCharacter>, Map<Int, DiarizedSpeakerLine>> {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawJson)
        val root = JsonParser.parseString(cleaned).asJsonObject
        val lineMap = LinkedHashMap<Int, DiarizedSpeakerLine>()
        val speakerGenders = LinkedHashMap<String, String>()
        root.getAsJsonArray("lines")?.forEach { el ->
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
        val media = if (audioChunkFile != null && audioChunkFile.exists() && audioChunkFile.length() in 1L..16_000_000L) {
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
        unsureFallbackVoiceId: String
    ): DubbingCastResult {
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
                "male" -> maleVoices.getOrNull(maleIdx++ % maleVoices.size.coerceAtLeast(1))?.voiceCode ?: unsureFallbackVoiceId
                "female" -> femaleVoices.getOrNull(femaleIdx++ % femaleVoices.size.coerceAtLeast(1))?.voiceCode ?: unsureFallbackVoiceId
                else -> unsureFallbackVoiceId
            }
            voiceMap[c.castId] = picked
        }

        val updated = segments.map { seg ->
            val voice = voiceMap[seg.speakerId] ?: when (normalizeGender(seg.speakerGender)) {
                "male" -> maleVoices.firstOrNull()?.voiceCode ?: unsureFallbackVoiceId
                "female" -> femaleVoices.firstOrNull()?.voiceCode ?: unsureFallbackVoiceId
                else -> unsureFallbackVoiceId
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
