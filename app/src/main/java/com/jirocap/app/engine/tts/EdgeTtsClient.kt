package com.jirocap.app.engine.tts

import com.google.gson.JsonParser
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

data class WordBoundaryMark(
    val offsetMs: Long,
    val durationMs: Long,
    val text: String
)

data class FlowLineSpan(
    val lineIndex: Int,
    val startMs: Long,
    val endMs: Long
)

data class EdgeSynthesisResult(
    val audioBytes: ByteArray,
    val wordBoundaries: List<WordBoundaryMark>
)

/**
 * Microsoft Edge Neural TTS client supporting:
 * - Classic line-by-line synthesis
 * - Studio 99 v63-flow continuous group synthesis (`wordBoundaryEnabled=true`)
 */
object EdgeTtsClient {
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"

    suspend fun synthesizeToMp3(
        text: String,
        voiceName: String = "my-MM-NilarNeural",
        ratePercent: Int = 0,
        pitchHz: Int = 0,
        enableWordBoundary: Boolean = false,
        outputFile: File
    ): EdgeSynthesisResult = withContext(Dispatchers.IO) {
        val result = synthesizeBytes(text, voiceName, ratePercent, pitchHz, enableWordBoundary)
        outputFile.parentFile?.mkdirs()
        outputFile.writeBytes(result.audioBytes)
        result
    }

    suspend fun synthesizeBytes(
        text: String,
        voiceName: String,
        ratePercent: Int,
        pitchHz: Int,
        enableWordBoundary: Boolean
    ): EdgeSynthesisResult = withContext(Dispatchers.IO) {
        val secMsGec = EdgeTtsDrm.generateSecMsGec()
        val connId = UUID.randomUUID().toString().replace("-", "")
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN&Sec-MS-GEC=$secMsGec&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}&ConnectionId=$connId"

        val request = Request.Builder()
            .url(url)
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("User-Agent", HttpClientProvider.BROWSER_USER_AGENT)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .build()

        val deferred = CompletableDeferred<EdgeSynthesisResult>()
        val audioOut = ByteArrayOutputStream()
        val boundaries = mutableListOf<WordBoundaryMark>()
        val reqId = UUID.randomUUID().toString().replace("-", "")

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = rfc1123Now()
                val configMsg = "X-Timestamp:$ts\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"$enableWordBoundary"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                webSocket.send(configMsg)

                val rateStr = "${if (ratePercent >= 0) "+" else ""}${ratePercent.coerceIn(-40, 60)}%"
                val pitchStr = "${if (pitchHz >= 0) "+" else ""}${pitchHz.coerceIn(-25, 25)}Hz"
                val escaped = escapeXml(text)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='my-MM'>" +
                    "<voice name='$voiceName'><prosody pitch='$pitchStr' rate='$rateStr'>$escaped</prosody></voice></speak>"
                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:$ts\r\n" +
                    "Path:ssml\r\n\r\n$ssml"
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:audio.metadata")) {
                    val bodyIdx = text.indexOf("\r\n\r\n")
                    if (bodyIdx >= 0) {
                        boundaries += parseWordBoundaryJson(text.substring(bodyIdx + 4))
                    }
                } else if (text.contains("Path:turn.end")) {
                    val bytes = audioOut.toByteArray()
                    if (bytes.isEmpty()) {
                        deferred.completeExceptionally(IllegalStateException("EdgeTTS returned empty audio"))
                    } else {
                        deferred.complete(EdgeSynthesisResult(bytes, boundaries.toList()))
                    }
                    webSocket.close(1000, "done")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val dataOffset = 2 + headerLen
                if (dataOffset < arr.size) {
                    audioOut.write(arr, dataOffset, arr.size - dataOffset)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val msg = if (code != null) "EdgeTTS WebSocket HTTP $code: ${t.message}" else "EdgeTTS error: ${t.message}"
                DiagnosticsLogger.warn("EdgeTTS", msg)
                if (!deferred.isCompleted) {
                    deferred.completeExceptionally(IllegalStateException(msg, t))
                }
            }
        }

        val ws = HttpClientProvider.defaultClient.newWebSocket(request, listener)
        try {
            withTimeout(45_000L) { deferred.await() }
        } finally {
            runCatching { ws.close(1000, "finished") }
        }
    }

    fun parseWordBoundaryJson(rawJson: String): List<WordBoundaryMark> {
        val out = mutableListOf<WordBoundaryMark>()
        runCatching {
            val root = JsonParser.parseString(rawJson.trim()).asJsonObject
            val arr = root.getAsJsonArray("Metadata") ?: return out
            for (el in arr) {
                if (!el.isJsonObject) continue
                val item = el.asJsonObject
                if (item.get("Type")?.asString != "WordBoundary") continue
                val data = item.getAsJsonObject("Data") ?: continue
                // EdgeTTS returns ticks (100ns units) -> divide by 10_000 for milliseconds
                val offsetMs = (data.get("Offset")?.asLong ?: 0L) / 10_000L
                val durMs = (data.get("Duration")?.asLong ?: 0L) / 10_000L
                val txt = data.getAsJsonObject("text")?.get("Text")?.asString.orEmpty()
                out += WordBoundaryMark(offsetMs, durMs, txt)
            }
        }
        return out
    }

    /**
     * Maps a Flow group's consecutive script lines to exact [startMs, endMs] spans
     * using EdgeTTS WordBoundary timings (falling back gracefully to character proportion).
     */
    fun computeFlowLineTimeSpans(
        lines: List<String>,
        boundaries: List<WordBoundaryMark>,
        totalDurationMs: Long
    ): List<FlowLineSpan> {
        if (lines.isEmpty()) return emptyList()
        val safeTotal = totalDurationMs.coerceAtLeast(lines.size * 200L)
        if (boundaries.size >= lines.size) {
            val spans = mutableListOf<FlowLineSpan>()
            var bCursor = 0
            val totalChars = lines.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            var consumedChars = 0
            var prevEnd = 0L
            for ((idx, line) in lines.withIndex()) {
                val startMs = if (idx == 0) 0L else prevEnd
                consumedChars += line.length.coerceAtLeast(1)
                val targetBoundaryIdx = if (idx == lines.lastIndex) {
                    boundaries.lastIndex
                } else {
                    val frac = consumedChars.toDouble() / totalChars.toDouble()
                    ((frac * boundaries.size).toInt() - 1).coerceIn(bCursor, boundaries.lastIndex)
                }
                bCursor = (targetBoundaryIdx + 1).coerceAtMost(boundaries.lastIndex)
                val rawEnd = if (idx == lines.lastIndex) {
                    safeTotal
                } else {
                    val mark = boundaries[targetBoundaryIdx]
                    (mark.offsetMs + mark.durationMs).coerceIn(startMs + 150L, safeTotal - 100L)
                }
                spans += FlowLineSpan(idx, startMs, rawEnd)
                prevEnd = rawEnd
            }
            return spans
        }
        // Fallback: proportional char split
        val totalChars = lines.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
        var cursorMs = 0L
        return lines.mapIndexed { idx, line ->
            val start = cursorMs
            val end = if (idx == lines.lastIndex) {
                safeTotal
            } else {
                val slice = (safeTotal * (line.length.coerceAtLeast(1).toDouble() / totalChars)).toLong().coerceAtLeast(200L)
                (start + slice).coerceAtMost(safeTotal - (lines.lastIndex - idx) * 100L)
            }
            cursorMs = end
            FlowLineSpan(idx, start, end)
        }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun rfc1123Now(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT'Z", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
