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

object TranscriptionEngine {
    private val srtTimeRegex = Regex("""(\d+):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d+):(\d{2}):(\d{2})[,.](\d{1,3})""")

    fun parseSrt(srtContent: String, projectId: String): List<SegmentEntity> {
        val blocks = srtContent.replace("\r\n", "\n").trim().split(Regex("""\n\s*\n"""))
        val out = mutableListOf<SegmentEntity>()
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLineIdx = lines.indexOfFirst { srtTimeRegex.containsMatchIn(it) }
            if (timeLineIdx < 0) continue
            val m = srtTimeRegex.find(lines[timeLineIdx]) ?: continue
            val startMs = toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val text = lines.drop(timeLineIdx + 1).joinToString(" ").trim()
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
        val paddedMs = ms.padEnd(3, '0').take(3).toLong()
        return h.toLong() * 3_600_000L + m.toLong() * 60_000L + s.toLong() * 1_000L + paddedMs
    }
}
