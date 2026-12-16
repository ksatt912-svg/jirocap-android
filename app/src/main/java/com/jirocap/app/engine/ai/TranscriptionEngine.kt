package com.jirocap.app.engine.ai

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioPcmDsp
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import kotlin.math.max

object TranscriptionEngine {
    private const val MAX_GEMINI_AUDIO_BYTES = 2_500_000L
    private const val GEMINI_AUDIO_WINDOW_MS = 60_000L // 1-min mono 16kHz WAV (~1.92 MB) prevents output truncation & missed lines
    private const val MAX_GROQ_WAV_BYTES = 20_000_000L
    private const val GROQ_WAV_WINDOW_MS = 480_000L // 8-min mono 16kHz WAV (~15.36 MB) under Groq 25MB limit
    private val segmentLineFallbackRegex = Regex(
        """["']?start["']?\s*:\s*(-?\d+(?:\.\d+)?)\s*,\s*["']?end["']?\s*:\s*(-?\d+(?:\.\d+)?)\s*,\s*["']?text["']?\s*:\s*"([\s\S]*)"\s*\}?\s*$"""
    )
    private val srtTimeRegex = Regex("""(\d+):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d+):(\d{2}):(\d{2})[,.](\d{1,3})""")
    private val vttTimeRegex = Regex("""(?:(\d+):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d+):)?(\d{2}):(\d{2})[.,](\d{1,3})""")
    private val ytInlineLineRegex = Regex("""^\s*\[?(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[,.](\d{1,3}))?\]?\s*(.*)$""")
    private val ytBareTimeRegex = Regex("""^\s*\[?(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[,.](\d{1,3}))?\]?\s*$""")
    private val htmlOrVttTagRegex = Regex("""<[^>]+>""")
    private val noSpaceJoinSuffixes = setOf("n't", "'ll", "'re", "'ve", "'m", "'s", "'d")

    private class MalformedTranscriptJsonException(message: String) : IllegalStateException(message)

    private fun executeOkHttp(request: Request, preferHttp11: Boolean): Pair<Int, String> {
        val client = HttpClientProvider.clientForAttempt(preferHttp11 = preferHttp11, longRunningCall = false)
        client.newCall(request).execute().use { resp ->
            return resp.code to resp.body?.string().orEmpty()
        }
    }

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
        transcribeAudioFileInternal(
            audioFile = audioFile,
            projectId = projectId,
            settings = settings,
            offsetMs = offsetMs
        )
    }

    internal suspend fun transcribeAudioFileInternal(
        audioFile: File,
        projectId: String,
        settings: AppSettings,
        offsetMs: Long = 0L,
        groqExecutor: suspend (Request, Boolean) -> Pair<Int, String> = ::executeOkHttp,
        geminiTextFn: suspend (String, AppSettings, List<InlineMediaPart>) -> String = { p, s, m ->
            LlmTranslationEngine.generateText(p, s, mediaParts = m, requireGemini = true)
        },
        delayFn: suspend (Long) -> Unit = { delay(it) }
    ): List<SegmentEntity> {
        val canAttemptGroq = settings.groqApiKey.isNotBlank() &&
            (audioFile.length() < MAX_GROQ_WAV_BYTES || audioFile.extension.equals("wav", ignoreCase = true))
        if (canAttemptGroq) {
            try {
                val segs = transcribeWithGroqWhisper(
                    audioFile = audioFile,
                    projectId = projectId,
                    apiKey = settings.groqApiKey,
                    offsetMs = offsetMs,
                    httpExecutor = groqExecutor,
                    delayFn = delayFn
                )
                if (segs.isNotEmpty()) return segs
                DiagnosticsLogger.warn("Transcribe", "Groq Whisper returned 0 segments -> falling back to Gemini Audio")
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                DiagnosticsLogger.warn(
                    "Transcribe",
                    "Groq Whisper failed (${err.message}) -> falling back to Gemini Audio",
                    err
                )
            }
        } else if (settings.groqApiKey.isNotBlank()) {
            DiagnosticsLogger.info(
                "Transcribe",
                "Audio ${audioFile.name} (${audioFile.length() / 1_048_576}MB non-WAV) exceeds Groq limit -> using Gemini Audio"
            )
        }
        return transcribeWithGeminiAudio(
            audioFile = audioFile,
            projectId = projectId,
            settings = settings,
            offsetMs = offsetMs,
            geminiTextFn = geminiTextFn,
            delayFn = delayFn
        )
    }

    internal suspend fun transcribeWithGroqWhisper(
        audioFile: File,
        projectId: String,
        apiKey: String,
        offsetMs: Long,
        httpExecutor: suspend (Request, Boolean) -> Pair<Int, String> = ::executeOkHttp,
        delayFn: suspend (Long) -> Unit = { delay(it) }
    ): List<SegmentEntity> {
        val totalDurationMs = if (audioFile.extension.equals("wav", ignoreCase = true)) {
            AudioPcmDsp.readWavDurationMs(audioFile)
        } else 0L

        if (audioFile.extension.equals("wav", ignoreCase = true) &&
            audioFile.length() > MAX_GROQ_WAV_BYTES &&
            totalDurationMs > 0L
        ) {
            val allSegments = mutableListOf<SegmentEntity>()
            var winStart = 0L
            var winIdx = 0
            while (winStart < totalDurationMs) {
                val winEnd = minOf(totalDurationMs, winStart + GROQ_WAV_WINDOW_MS)
                val tempWav = File(audioFile.parentFile, ".groq_win_${winIdx++}.wav")
                try {
                    HttpClientProvider.writeToFileAtomically(tempWav) { tmp ->
                        AudioPcmDsp.sliceWavFileMono(audioFile, winStart, winEnd, tmp)
                    }
                    if (tempWav.exists() && tempWav.length() > 44L) {
                        allSegments += transcribeSingleGroqChunk(
                            audioFile = tempWav,
                            projectId = projectId,
                            apiKey = apiKey,
                            offsetMs = offsetMs + winStart,
                            httpExecutor = httpExecutor,
                            delayFn = delayFn
                        )
                    }
                } finally {
                    runCatching { tempWav.delete() }
                }
                winStart = winEnd
            }
            return allSegments.mapIndexed { idx, seg ->
                seg.copy(orderIndex = idx, beatId = "L${idx + 1}")
            }
        }

        return transcribeSingleGroqChunk(
            audioFile = audioFile,
            projectId = projectId,
            apiKey = apiKey,
            offsetMs = offsetMs,
            httpExecutor = httpExecutor,
            delayFn = delayFn
        )
    }

    private suspend fun transcribeSingleGroqChunk(
        audioFile: File,
        projectId: String,
        apiKey: String,
        offsetMs: Long,
        httpExecutor: suspend (Request, Boolean) -> Pair<Int, String>,
        delayFn: suspend (Long) -> Unit
    ): List<SegmentEntity> {
        val mediaType = when (audioFile.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            else -> "audio/wav"
        }.toMediaType()
        var preferHttp11 = false

        val raw = NetworkRetryPolicy.retrySuspendWithBackoff(
            tag = "GroqWhisper",
            maxAttempts = 3,
            baseDelayMs = 800L,
            maxDelayMs = 6_000L,
            delayFn = delayFn,
            onBeforeRetry = { _, err, kind, _ ->
                if (kind == HttpFailureKind.TRANSIENT_IO || NetworkRetryPolicy.isConnectionResetOrIo(err)) {
                    preferHttp11 = true
                }
            }
        ) {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", audioFile.name, audioFile.asRequestBody(mediaType))
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("response_format", "verbose_json")
                .build()
            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .addHeader("Authorization", "Bearer $apiKey")
                .post(body)
                .build()
            val (code, respBody) = httpExecutor(req, preferHttp11)
            if (code !in 200..299) {
                throw HttpStatusException(code, respBody, "Groq Whisper HTTP $code: ${respBody.take(200)}")
            }
            respBody
        }

        val root = LlmTranslationEngine.parseJsonLenient(raw)?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return emptyList()
        val arr = root.get("segments")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = mutableListOf<SegmentEntity>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val startSec = o.get("start").asDoubleOrNull() ?: continue
            val endSec = o.get("end").asDoubleOrNull() ?: (startSec + 1.0)
            val sMs = offsetMs + (startSec * 1000.0).toLong().coerceAtLeast(0L)
            val eMs = offsetMs + (endSec * 1000.0).toLong().coerceAtLeast(0L)
            val text = o.get("text").asStringOrNull()?.trim().orEmpty()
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

    private suspend fun transcribeWithGeminiAudio(
        audioFile: File,
        projectId: String,
        settings: AppSettings,
        offsetMs: Long,
        geminiTextFn: suspend (String, AppSettings, List<InlineMediaPart>) -> String,
        delayFn: suspend (Long) -> Unit
    ): List<SegmentEntity> {
        val totalDurationMs = if (audioFile.extension.equals("wav", ignoreCase = true)) {
            AudioPcmDsp.readWavDurationMs(audioFile)
        } else 0L

        if (audioFile.extension.equals("wav", ignoreCase = true) &&
            (audioFile.length() > MAX_GEMINI_AUDIO_BYTES || totalDurationMs > GEMINI_AUDIO_WINDOW_MS) &&
            totalDurationMs > 0L
        ) {
            val allSegments = mutableListOf<SegmentEntity>()
            var winStart = 0L
            var winIdx = 0
            while (winStart < totalDurationMs) {
                val winEnd = minOf(totalDurationMs, winStart + GEMINI_AUDIO_WINDOW_MS)
                val tempWav = File(audioFile.parentFile, ".transcribe_win_${winIdx++}.wav")
                try {
                    HttpClientProvider.writeToFileAtomically(tempWav) { tmp ->
                        AudioPcmDsp.sliceWavFileMono(audioFile, winStart, winEnd, tmp)
                    }
                    if (tempWav.exists() && tempWav.length() > 44L) {
                        val chunkSegs = transcribeSingleAudioChunkWithGemini(
                            audioFile = tempWav,
                            projectId = projectId,
                            settings = settings,
                            offsetMs = offsetMs + winStart,
                            geminiTextFn = geminiTextFn,
                            delayFn = delayFn
                        )
                        allSegments += chunkSegs

                        // If Gemini output truncated mid-window (>18s left before window end), recover the tail
                        val winDur = winEnd - winStart
                        val lastRelEnd = ((chunkSegs.maxOfOrNull { it.endMs } ?: (offsetMs + winStart)) - offsetMs)
                        if (winDur > 30_000L && chunkSegs.isNotEmpty() && winEnd - lastRelEnd > 18_000L) {
                            val tailStart = (lastRelEnd - 1_000L).coerceAtLeast(winStart)
                            val tailWav = File(audioFile.parentFile, ".transcribe_tail_${winIdx}.wav")
                            try {
                                HttpClientProvider.writeToFileAtomically(tailWav) { tmp ->
                                    AudioPcmDsp.sliceWavFileMono(audioFile, tailStart, winEnd, tmp)
                                }
                                if (tailWav.exists() && tailWav.length() > 44L) {
                                    val tailSegs = transcribeSingleAudioChunkWithGemini(
                                        audioFile = tailWav,
                                        projectId = projectId,
                                        settings = settings,
                                        offsetMs = offsetMs + tailStart,
                                        geminiTextFn = geminiTextFn,
                                        delayFn = delayFn
                                    )
                                    tailSegs.forEach { ts ->
                                        val dup = allSegments.any { kotlin.math.abs(it.startMs - ts.startMs) < 900L }
                                        if (!dup) allSegments += ts
                                    }
                                }
                            } finally {
                                runCatching { tailWav.delete() }
                            }
                        }
                    }
                } finally {
                    runCatching { tempWav.delete() }
                }
                winStart = winEnd
            }
            return allSegments.mapIndexed { idx, seg ->
                seg.copy(orderIndex = idx, beatId = "L${idx + 1}")
            }
        }

        return transcribeSingleAudioChunkWithGemini(
            audioFile = audioFile,
            projectId = projectId,
            settings = settings,
            offsetMs = offsetMs,
            geminiTextFn = geminiTextFn,
            delayFn = delayFn
        )
    }

    private suspend fun transcribeSingleAudioChunkWithGemini(
        audioFile: File,
        projectId: String,
        settings: AppSettings,
        offsetMs: Long,
        geminiTextFn: suspend (String, AppSettings, List<InlineMediaPart>) -> String,
        delayFn: suspend (Long) -> Unit
    ): List<SegmentEntity> {
        val prompt = """
            Transcribe EVERY SINGLE spoken line of the attached audio verbatim in its original language without skipping or summarizing.
            Include short reactions/replies too. Escape all double quotes inside text strings as \" and keep JSON strictly valid.
            Return JSON ONLY: {"segments":[{"start":0.0,"end":3.2,"text":"..."}]} measured from the start of THIS audio file.
        """.trimIndent()
        val mime = when (audioFile.extension.lowercase()) {
            "mp3" -> "audio/mp3"
            "m4a", "mp4" -> "audio/mp4"
            else -> "audio/wav"
        }
        val media = listOf(InlineMediaPart(mime, HttpClientProvider.encodeBase64(audioFile.readBytes())))

        return NetworkRetryPolicy.retrySuspendWithBackoff(
            tag = "Transcribe",
            maxAttempts = 3,
            baseDelayMs = 600L,
            maxDelayMs = 4_000L,
            delayFn = delayFn,
            shouldRetry = { err, kind ->
                NetworkRetryPolicy.isRetryable(kind) ||
                    kind == HttpFailureKind.EMPTY_OR_MALFORMED ||
                    err is MalformedTranscriptJsonException
            }
        ) { attempt ->
            val raw = geminiTextFn(prompt, settings, media)
            tryParseTranscriptSegmentsJson(raw, projectId, offsetMs)
                ?: run {
                    DiagnosticsLogger.warn(
                        "Transcribe",
                        "Malformed transcript JSON on attempt ${attempt + 1}: ${raw.take(120)}"
                    )
                    throw MalformedTranscriptJsonException("Transcription returned invalid JSON: ${raw.take(160)}")
                }
        }
    }

    internal fun parseTranscriptSegmentsJson(
        rawResponse: String,
        projectId: String,
        offsetMs: Long = 0L
    ): List<SegmentEntity> = tryParseTranscriptSegmentsJson(rawResponse, projectId, offsetMs) ?: emptyList()

    internal fun tryParseTranscriptSegmentsJson(
        rawResponse: String,
        projectId: String,
        offsetMs: Long = 0L
    ): List<SegmentEntity>? {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawResponse)
        if (cleaned.isBlank()) return null

        val out = mutableListOf<SegmentEntity>()
        fun appendObj(o: JsonObject) {
            val txt = o.get("text").asStringOrNull()?.trim().orEmpty()
            if (txt.isBlank()) return
            val startSec = o.get("start").asDoubleOrNull() ?: 0.0
            val endSec = o.get("end").asDoubleOrNull() ?: (startSec + 1.0)
            val sMs = offsetMs + (startSec * 1000.0).toLong().coerceAtLeast(0L)
            val eMs = offsetMs + (endSec * 1000.0).toLong().coerceAtLeast(0L)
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

        val root = LlmTranslationEngine.parseJsonLenient(cleaned)
        if (root != null) {
            val arr = when {
                root.isJsonArray -> root.asJsonArray
                root.isJsonObject -> {
                    val obj = root.asJsonObject
                    val segs = obj.get("segments")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (segs != null) {
                        segs
                    } else if (obj.has("text") && !cleaned.startsWith("[")) {
                        // Bare multi-object `{"start":...},{"start":...}` parsed only its first object under LENIENT
                        val wrapped = LlmTranslationEngine.parseJsonLenient("[$cleaned]")
                        if (wrapped != null && wrapped.isJsonArray) wrapped.asJsonArray else null
                    } else null
                }
                else -> null
            }
            if (arr != null) {
                arr.forEach { el -> if (el.isJsonObject) appendObj(el.asJsonObject) }
                return out
            }
        }

        // Fallback recovery for truncated arrays or isolated malformed/unescaped-quote objects
        for (candidate in LlmTranslationEngine.extractObjectCandidates(cleaned)) {
            val obj = LlmTranslationEngine.parseJsonLenient(candidate)?.takeIf { it.isJsonObject }?.asJsonObject
            if (obj != null) {
                appendObj(obj)
                continue
            }
            val match = segmentLineFallbackRegex.find(candidate.trim())
            if (match != null) {
                val startSec = match.groupValues[1].toDoubleOrNull() ?: continue
                val endSec = match.groupValues[2].toDoubleOrNull() ?: (startSec + 1.0)
                val txt = match.groupValues[3].replace("\\\"", "\"").trim()
                if (txt.isNotBlank()) {
                    val sMs = offsetMs + (startSec * 1000.0).toLong().coerceAtLeast(0L)
                    val eMs = offsetMs + (endSec * 1000.0).toLong().coerceAtLeast(0L)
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
            }
        }
        return if (out.isNotEmpty()) out else null
    }

    private fun JsonElement?.asDoubleOrNull(): Double? {
        if (this == null || !isJsonPrimitive) return null
        return runCatching { asDouble }.getOrNull() ?: runCatching { asString.trim().toDoubleOrNull() }.getOrNull()
    }

    private fun JsonElement?.asStringOrNull(): String? {
        if (this == null || !isJsonPrimitive) return null
        return runCatching { asString }.getOrNull()
    }

    private fun toMs(h: String, m: String, s: String, ms: String): Long {
        val paddedMs = ms.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return (h.toLongOrNull() ?: 0L) * 3_600_000L +
            (m.toLongOrNull() ?: 0L) * 60_000L +
            (s.toLongOrNull() ?: 0L) * 1_000L +
            paddedMs
    }
}
