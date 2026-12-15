package com.jirocap.app.engine.ai

import android.util.Base64
import com.google.gson.JsonParser
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import kotlin.math.max

object TranscriptionEngine {
    private val srtTimeRegex = Regex("""(\d+):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d+):(\d{2}):(\d{2})[,.](\d{1,3})""")
    private val vttTimeRegex = Regex("""(?:(\d+):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d+):)?(\d{2}):(\d{2})[.,](\d{1,3})""")
    private val ytInlineLineRegex = Regex("""^\s*\[?(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[,.](\d{1,3}))?\]?\s*(.*)$""")
    private val ytBareTimeRegex = Regex("""^\s*\[?(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[,.](\d{1,3}))?\]?\s*$""")
    private val htmlOrVttTagRegex = Regex("""<[^>]+>""")
    private val noSpaceJoinSuffixes = setOf("n't", "'ll", "'re", "'ve", "'m", "'s", "'d")

    /**
     * Universal subtitle/transcript importer supporting:
     * 1. Standard .SRT
     * 2. WebVTT (.VTT) with inline tag stripping & YouTube rolling-line deduplication
     * 3. Timestamped YouTube transcripts ([00:00:09] text or 00:00:09\ntext) with Smart Fragment Merging
     */
    fun parseSrt(rawContent: String, projectId: String): List<SegmentEntity> {
        val normalized = rawContent.replace("\uFEFF", "").replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return emptyList()

        return when {
            srtTimeRegex.containsMatchIn(normalized) && !normalized.startsWith("WEBVTT", ignoreCase = true) ->
                parseStandardSrt(normalized, projectId)
            normalized.startsWith("WEBVTT", ignoreCase = true) || vttTimeRegex.containsMatchIn(normalized) ->
                parseWebVtt(normalized, projectId)
            else ->
                parseTimestampedTranscript(normalized, projectId)
        }
    }

    private fun parseStandardSrt(srtContent: String, projectId: String): List<SegmentEntity> {
        val blocks = srtContent.split(Regex("""\n\s*\n"""))
        val out = mutableListOf<SegmentEntity>()
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLineIdx = lines.indexOfFirst { srtTimeRegex.containsMatchIn(it) }
            if (timeLineIdx < 0) continue
            val m = srtTimeRegex.find(lines[timeLineIdx]) ?: continue
            val startMs = toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val text = cleanCaptionText(lines.drop(timeLineIdx + 1).joinToString(" "))
            if (text.isBlank()) continue
            out += SegmentEntity(
                projectId = projectId,
                orderIndex = out.size,
                beatId = "L${out.size + 1}",
                startMs = startMs,
                endMs = endMs.coerceAtLeast(startMs + 300L),
                originalText = text,
                status = SegmentStatus.TRANSCRIBED.name
            )
        }
        return out
    }

    private fun parseWebVtt(vttContent: String, projectId: String): List<SegmentEntity> {
        val blocks = vttContent.split(Regex("""\n\s*\n"""))
        val rawCues = mutableListOf<Triple<Long, Long, String>>()
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines.first().startsWith("WEBVTT", ignoreCase = true) ||
                lines.first().startsWith("NOTE", ignoreCase = true) ||
                lines.first().startsWith("STYLE", ignoreCase = true)
            ) {
                continue
            }
            val timeLineIdx = lines.indexOfFirst { vttTimeRegex.containsMatchIn(it) }
            if (timeLineIdx < 0) continue
            val m = vttTimeRegex.find(lines[timeLineIdx]) ?: continue
            val startMs = toMs(
                m.groupValues[1].ifBlank { "0" },
                m.groupValues[2],
                m.groupValues[3],
                m.groupValues[4]
            )
            val endMs = toMs(
                m.groupValues[5].ifBlank { "0" },
                m.groupValues[6],
                m.groupValues[7],
                m.groupValues[8]
            )
            val cleanedLines = lines.drop(timeLineIdx + 1)
                .map { cleanCaptionText(it) }
                .filter { it.isNotBlank() }
            if (cleanedLines.isEmpty()) continue

            // Deduplicate YouTube rolling VTT cues where line 1 repeats the previous cue's trailing line
            val prevText = rawCues.lastOrNull()?.third.orEmpty()
            val dedupedText = if (cleanedLines.size >= 2 && prevText.endsWith(cleanedLines.first())) {
                cleanedLines.drop(1).joinToString(" ")
            } else {
                cleanedLines.joinToString(" ")
            }.trim()
            if (dedupedText.isBlank() || dedupedText == prevText) continue
            rawCues += Triple(startMs, endMs.coerceAtLeast(startMs + 300L), dedupedText)
        }

        return rawCues.mapIndexed { idx, (s, e, txt) ->
            SegmentEntity(
                projectId = projectId,
                orderIndex = idx,
                beatId = "L${idx + 1}",
                startMs = s,
                endMs = e,
                originalText = txt,
                status = SegmentStatus.TRANSCRIBED.name
            )
        }
    }

    private fun parseTimestampedTranscript(raw: String, projectId: String): List<SegmentEntity> {
        val lines = raw.lines()
        val entries = mutableListOf<Pair<Long, String>>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) {
                i++
                continue
            }
            val bare = ytBareTimeRegex.matchEntire(line)
            if (bare != null) {
                val tsMs = toMs(
                    bare.groupValues[1].ifBlank { "0" },
                    bare.groupValues[2],
                    bare.groupValues[3],
                    bare.groupValues[4].ifBlank { "0" }
                )
                val textParts = mutableListOf<String>()
                var j = i + 1
                while (j < lines.size) {
                    val nextLine = lines[j].trim()
                    if (nextLine.isEmpty()) {
                        j++
                        continue
                    }
                    if (ytBareTimeRegex.matches(nextLine) || ytInlineLineRegex.matches(nextLine)) break
                    textParts += nextLine
                    j++
                }
                val combined = cleanCaptionText(textParts.joinToString(" "))
                if (combined.isNotBlank()) entries += tsMs to combined
                i = j
                continue
            }

            val inline = ytInlineLineRegex.matchEntire(line)
            if (inline != null) {
                val tsMs = toMs(
                    inline.groupValues[1].ifBlank { "0" },
                    inline.groupValues[2],
                    inline.groupValues[3],
                    inline.groupValues[4].ifBlank { "0" }
                )
                val txt = cleanCaptionText(inline.groupValues[5])
                if (txt.isNotBlank()) entries += tsMs to txt
            }
            i++
        }

        if (entries.isEmpty()) return emptyList()
        val merged = mergeTranscriptFragments(entries)
        return merged.mapIndexed { idx, (startMs, text) ->
            val nextStart = merged.getOrNull(idx + 1)?.first
            val wordCount = text.split(Regex("""\s+""")).count { it.isNotBlank() }
            val estDurMs = max(1_400L, wordCount * 380L).coerceAtMost(9_000L)
            val endMs = if (nextStart != null && nextStart > startMs) {
                minOf(nextStart, startMs + estDurMs).coerceAtLeast(startMs + 800L)
            } else {
                startMs + estDurMs
            }
            SegmentEntity(
                projectId = projectId,
                orderIndex = idx,
                beatId = "L${idx + 1}",
                startMs = startMs,
                endMs = endMs,
                originalText = text,
                status = SegmentStatus.TRANSCRIBED.name
            )
        }
    }

    internal fun mergeTranscriptFragments(entries: List<Pair<Long, String>>): List<Pair<Long, String>> {
        if (entries.isEmpty()) return emptyList()
        val out = mutableListOf<Pair<Long, String>>()
        var curStart = entries.first().first
        var prevStart = curStart
        var curText = entries.first().second.trim()

        for (idx in 1 until entries.size) {
            val (nextStart, rawNext) = entries[idx]
            val nextText = rawNext.trim()
            if (nextText.isEmpty()) continue

            val stepGapMs = (nextStart - prevStart).coerceAtLeast(0L)
            val totalSpanMs = (nextStart - curStart).coerceAtLeast(0L)
            val isPunctOrContraction = startsWithPunctuationOrContraction(nextText)
            val isMidWordSplit = looksLikeMidWordSplit(curText, nextText)
            val curEndsSentence = endsSentence(curText)

            val shouldAttachNoSpace = isPunctOrContraction || isMidWordSplit
            val shouldMergeWithSpace = !curEndsSentence &&
                stepGapMs <= 7_000L &&
                totalSpanMs <= 16_000L &&
                (curText.length + nextText.length + 1) <= 145

            if (shouldAttachNoSpace) {
                curText = curText + nextText
                prevStart = nextStart
            } else if (shouldMergeWithSpace) {
                curText = "$curText $nextText"
                prevStart = nextStart
            } else {
                out += curStart to curText.trim()
                curStart = nextStart
                prevStart = nextStart
                curText = nextText
            }
        }
        if (curText.isNotBlank()) {
            out += curStart to curText.trim()
        }
        return out
    }

    private fun startsWithPunctuationOrContraction(next: String): Boolean {
        val first = next.firstOrNull() ?: return false
        if (first in setOf('.', ',', '!', '?', ';', ':', ')', ']', '”', '’', '။', '…')) return true
        return noSpaceJoinSuffixes.any { next.startsWith(it, ignoreCase = true) && (next.length == it.length || !next[it.length].isLetter()) }
    }

    private fun looksLikeMidWordSplit(prev: String, next: String): Boolean {
        val lastToken = prev.substringAfterLast(' ')
        if (lastToken.isEmpty() || !lastToken.last().isLetter()) return false
        // Common YouTube auto-caption splits like "ca" + "n't" or "gon" + "na"
        if (lastToken.equals("ca", ignoreCase = true) && next.startsWith("n't", ignoreCase = true)) return true
        return false
    }

    private fun endsSentence(text: String): Boolean {
        val trimmed = text.trimEnd('"', '\'', '”', '’', ')', ']')
        val last = trimmed.lastOrNull() ?: return false
        return last == '.' || last == '!' || last == '?' || last == '။' || last == '…' || last == '。' || last == '！' || last == '？'
    }

    private fun cleanCaptionText(raw: String): String =
        raw.replace(htmlOrVttTagRegex, "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    suspend fun transcribeAudioFile(
        audioFile: File,
        projectId: String,
        settings: AppSettings,
        offsetMs: Long = 0L
    ): List<SegmentEntity> = withContext(Dispatchers.IO) {
        if (settings.groqApiKey.isNotBlank() && audioFile.length() < 24_000_000L) {
            runCatching { transcribeWithGroqWhisper(audioFile, projectId, settings.groqApiKey, offsetMs) }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return@withContext it }
        }
        transcribeWithGeminiAudio(audioFile, projectId, settings, offsetMs)
    }

    private fun transcribeWithGroqWhisper(
        audioFile: File,
        projectId: String,
        apiKey: String,
        offsetMs: Long
    ): List<SegmentEntity> {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", "whisper-large-v3-turbo")
            .addFormDataPart("response_format", "verbose_json")
            .build()
        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/audio/transcriptions")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        HttpClientProvider.defaultClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("Groq Whisper HTTP ${resp.code}: ${raw.take(200)}")
            val root = JsonParser.parseString(raw).asJsonObject
            val arr = root.getAsJsonArray("segments") ?: return emptyList()
            val out = mutableListOf<SegmentEntity>()
            for (el in arr) {
                val o = el.asJsonObject
                val sMs = offsetMs + (o.get("start").asDouble * 1000.0).toLong()
                val eMs = offsetMs + (o.get("end").asDouble * 1000.0).toLong()
                val text = o.get("text").asString.trim()
                if (text.isBlank()) continue
                out += SegmentEntity(
                    projectId = projectId,
                    orderIndex = out.size,
                    beatId = "L${out.size + 1}",
                    startMs = sMs,
                    endMs = eMs.coerceAtLeast(sMs + 300L),
                    originalText = text,
                    status = SegmentStatus.TRANSCRIBED.name
                )
            }
            return out
        }
    }

    private suspend fun transcribeWithGeminiAudio(
        audioFile: File,
        projectId: String,
        settings: AppSettings,
        offsetMs: Long
    ): List<SegmentEntity> {
        val prompt = """
            Transcribe every spoken word of the attached audio verbatim in its original language.
            Return JSON ONLY: {"segments":[{"start":0.0,"end":3.2,"text":"..."}]} measured from the start of THIS audio file.
        """.trimIndent()
        val mime = if (audioFile.extension.equals("mp3", true)) "audio/mp3" else "audio/wav"
        val media = listOf(InlineMediaPart(mime, Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)))
        val raw = LlmTranslationEngine.generateText(prompt, settings, mediaParts = media, requireGemini = true)
        val cleaned = LlmTranslationEngine.extractJsonBlock(raw)
        val root = JsonParser.parseString(cleaned)
        val arr = if (root.isJsonArray) root.asJsonArray else root.asJsonObject.getAsJsonArray("segments")
        val out = mutableListOf<SegmentEntity>()
        arr?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            val sMs = offsetMs + ((o.get("start")?.asDouble ?: 0.0) * 1000.0).toLong()
            val eMs = offsetMs + ((o.get("end")?.asDouble ?: 1.0) * 1000.0).toLong()
            val txt = o.get("text")?.asString?.trim().orEmpty()
            if (txt.isBlank()) return@forEach
            out += SegmentEntity(
                projectId = projectId,
                orderIndex = out.size,
                beatId = "L${out.size + 1}",
                startMs = sMs,
                endMs = eMs.coerceAtLeast(sMs + 300L),
                originalText = txt,
                status = SegmentStatus.TRANSCRIBED.name
            )
        }
        return out
    }

    private fun toMs(h: String, m: String, s: String, ms: String): Long {
        val paddedMs = ms.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return (h.toLongOrNull() ?: 0L) * 3_600_000L +
            (m.toLongOrNull() ?: 0L) * 60_000L +
            (s.toLongOrNull() ?: 0L) * 1_000L +
            paddedMs
    }
}
