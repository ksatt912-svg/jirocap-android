package com.jirocap.app.engine.tts

import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.engine.ai.HttpFailureKind
import com.jirocap.app.engine.ai.HttpStatusException
import com.jirocap.app.engine.ai.LlmTranslationEngine
import com.jirocap.app.engine.ai.NetworkRetryPolicy
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
 * - Sec-MS-GEC v2 DRM token + automatic server Date clock-skew retry on 403
 * - Transient socket/reset/WebSocket close retry with pool eviction & exponential backoff
 * - Atomic MP3 writes
 */
object EdgeTtsClient {
    private const val MAX_RETRY_ATTEMPTS = 5
    private const val BASE_RETRY_DELAY_MS = 800L
    private const val MAX_RETRY_DELAY_MS = 5_000L

    suspend fun synthesizeToMp3(
        text: String,
        voiceName: String = "my-MM-NilarNeural",
        ratePercent: Int = 0,
        pitchHz: Int = 0,
        enableWordBoundary: Boolean = false,
        outputFile: File,
        onTransientFailure: (suspend (Throwable) -> Unit)? = null
    ): EdgeSynthesisResult = withContext(Dispatchers.IO) {
        val result = synthesizeBytesInternal(
            text = text,
            voiceName = voiceName,
            ratePercent = ratePercent,
            pitchHz = pitchHz,
            enableWordBoundary = enableWordBoundary,
            onTransientFailure = onTransientFailure
        )
        HttpClientProvider.writeBytesAtomically(outputFile, result.audioBytes)
        result
    }

    suspend fun synthesizeBytes(
        text: String,
        voiceName: String,
        ratePercent: Int,
        pitchHz: Int,
        enableWordBoundary: Boolean
    ): EdgeSynthesisResult = withContext(Dispatchers.IO) {
        synthesizeBytesInternal(
            text = text,
            voiceName = voiceName,
            ratePercent = ratePercent,
            pitchHz = pitchHz,
            enableWordBoundary = enableWordBoundary
        )
    }

    internal suspend fun synthesizeBytesInternal(
        text: String,
        voiceName: String,
        ratePercent: Int,
        pitchHz: Int,
        enableWordBoundary: Boolean,
        attemptOnceFn: suspend (String, String, Int, Int, Boolean) -> EdgeSynthesisResult = ::synthesizeBytesOnce,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        pauseAwaitFn: suspend () -> Unit = { TaskPauseController.awaitIfPaused() },
        evictPoolsFn: () -> Unit = { HttpClientProvider.evictWebSocketPool() },
        onTransientFailure: (suspend (Throwable) -> Unit)? = null
    ): EdgeSynthesisResult {
        val cleaned = sanitizeForEdgeTts(text)
        if (cleaned.isEmpty()) {
            throw EmptyAudioException("Empty EdgeTTS text")
        }
        val chunks = splitTextByUtf8Bytes(cleaned, maxBytes = 2400)

        var activeVoice = voiceName
        var clockSkewRetried = false
        var multilingualFallbackTried = false
        var attempt = 0

        while (true) {
            pauseAwaitFn()
            try {
                if (chunks.size == 1) {
                    return attemptOnceFn(chunks[0], activeVoice, ratePercent, pitchHz, enableWordBoundary)
                }
                val combined = ByteArrayOutputStream()
                for (chunk in chunks) {
                    val part = attemptOnceFn(chunk, activeVoice, ratePercent, pitchHz, false)
                    combined.write(part.audioBytes)
                }
                val bytes = combined.toByteArray()
                if (bytes.isEmpty()) {
                    throw EmptyAudioException("EdgeTTS returned empty audio")
                }
                return EdgeSynthesisResult(bytes, emptyList())
            } catch (ce: CancellationException) {
                throw ce
            } catch (skew: ClockSkewRetryException) {
                if (!clockSkewRetried) {
                    clockSkewRetried = true
                    DiagnosticsLogger.log("EdgeTTS", "Adjusted clock skew from server Date header, retrying")
                    continue
                }
                throw HttpStatusException(403, "", skew.message ?: "EdgeTTS HTTP 403", skew)
            } catch (empty: EmptyAudioException) {
                if (!multilingualFallbackTried && !activeVoice.startsWith("my-MM-", ignoreCase = true)) {
                    multilingualFallbackTried = true
                    val fb = EdgeTtsDrm.fallbackBurmeseVoice(activeVoice)
                    DiagnosticsLogger.warn(
                        "EdgeTTS",
                        "Multilingual voice $activeVoice returned empty audio -> falling back to $fb"
                    )
                    activeVoice = fb
                    continue
                }
                if (attempt + 1 >= MAX_RETRY_ATTEMPTS) throw empty
                val backoffMs = NetworkRetryPolicy.computeBackoffDelayMs(
                    attemptIndex = attempt,
                    baseDelayMs = BASE_RETRY_DELAY_MS,
                    maxDelayMs = MAX_RETRY_DELAY_MS
                )
                DiagnosticsLogger.warn(
                    "EdgeTTS",
                    "Empty audio on attempt ${attempt + 1}/$MAX_RETRY_ATTEMPTS, retrying in ${backoffMs}ms"
                )
                delayFn(backoffMs)
                attempt++
            } catch (err: Throwable) {
                val kind = NetworkRetryPolicy.classifyFailure(err)
                val retryable = NetworkRetryPolicy.isRetryable(kind)
                if (attempt + 1 >= MAX_RETRY_ATTEMPTS || !retryable) {
                    throw err
                }
                if (kind == HttpFailureKind.TRANSIENT_IO || NetworkRetryPolicy.isConnectionResetOrIo(err)) {
                    runCatching { evictPoolsFn() }
                }
                runCatching { onTransientFailure?.invoke(err) }
                val backoffMs = NetworkRetryPolicy.computeBackoffDelayMs(
                    attemptIndex = attempt,
                    baseDelayMs = BASE_RETRY_DELAY_MS,
                    maxDelayMs = MAX_RETRY_DELAY_MS
                )
                DiagnosticsLogger.warn(
                    "EdgeTTS",
                    "Attempt ${attempt + 1}/$MAX_RETRY_ATTEMPTS failed ($kind), retrying in ${backoffMs}ms",
                    err
                )
                delayFn(backoffMs)
                attempt++
            }
        }
    }

    internal class ClockSkewRetryException(msg: String) : RuntimeException(msg)
    internal class EmptyAudioException(msg: String) : RuntimeException(msg)

    private suspend fun synthesizeBytesOnce(
        text: String,
        voiceName: String,
        ratePercent: Int,
        pitchHz: Int,
        enableWordBoundary: Boolean
    ): EdgeSynthesisResult {
        val secMsGec = EdgeTtsDrm.generateSecMsGecV2()
        val connId = EdgeTtsDrm.generateConnectionId()
        val reqId = EdgeTtsDrm.generateConnectionId()
        val muid = EdgeTtsDrm.generateMuid()
        val url = buildString {
            append(EdgeTtsDrm.WSS_BASE_URL)
            append("?TrustedClientToken=").append(urlEnc(EdgeTtsDrm.TRUSTED_CLIENT_TOKEN))
            append("&ConnectionId=").append(connId)
            append("&Sec-MS-GEC=").append(urlEnc(secMsGec))
            append("&Sec-MS-GEC-Version=").append(urlEnc(EdgeTtsDrm.SEC_MS_GEC_VERSION))
        }

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", EdgeTtsDrm.EDGE_ORIGIN)
            .header("User-Agent", EdgeTtsDrm.EDGE_USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$muid;")
            .build()

        val deferred = CompletableDeferred<EdgeSynthesisResult>()
        val audioOut = ByteArrayOutputStream()
        val boundaries = mutableListOf<WordBoundaryMark>()
        val formattedVoice = EdgeTtsDrm.formatVoiceName(voiceName)

        val listener = object : WebSocketListener() {
            @Volatile
            private var sawTurnEnd = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                EdgeTtsDrm.adjustClockSkewFromDateHeader(response.header("Date"))
                val ts = EdgeTtsDrm.formatEdgeTimestamp()
                val configMsg = "X-Timestamp:$ts\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"$enableWordBoundary"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""" +
                    "\r\n"
                webSocket.send(configMsg)

                val rateStr = "${if (ratePercent >= 0) "+" else ""}${ratePercent.coerceIn(-40, 60)}%"
                val pitchStr = "${if (pitchHz >= 0) "+" else ""}${pitchHz.coerceIn(-25, 25)}Hz"
                val escaped = escapeXml(text)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                    "<voice name='${escapeXml(formattedVoice)}'><prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>$escaped</prosody></voice></speak>"
                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${ts}Z\r\n" +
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
                    sawTurnEnd = true
                    val bytes = synchronized(audioOut) { audioOut.toByteArray() }
                    webSocket.close(1000, "done")
                    if (!deferred.isCompleted) {
                        if (bytes.isEmpty()) {
                            deferred.completeExceptionally(EmptyAudioException("EdgeTTS returned empty audio"))
                        } else {
                            deferred.complete(EdgeSynthesisResult(bytes, boundaries.toList()))
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val headerLen = ByteBuffer.wrap(arr, 0, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
                val dataOffset = 2 + headerLen
                if (dataOffset < arr.size) {
                    val headerStr = String(arr, 2, headerLen, Charsets.UTF_8)
                    if (headerStr.contains("Path:audio") && headerStr.contains("audio/mpeg")) {
                        synchronized(audioOut) {
                            audioOut.write(arr, dataOffset, arr.size - dataOffset)
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    if (sawTurnEnd) {
                        val bytes = synchronized(audioOut) { audioOut.toByteArray() }
                        if (bytes.isNotEmpty()) {
                            deferred.complete(EdgeSynthesisResult(bytes, boundaries.toList()))
                            return
                        }
                    }
                    deferred.completeExceptionally(
                        IllegalStateException("EdgeTTS closed before turn.end (code=$code, reason=$reason)")
                    )
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                if (code == 403 && EdgeTtsDrm.adjustClockSkewFromDateHeader(response.header("Date"))) {
                    if (!deferred.isCompleted) {
                        deferred.completeExceptionally(ClockSkewRetryException("EdgeTTS HTTP 403 with Date header"))
                    }
                    return
                }
                val msg = if (code != null) "EdgeTTS WebSocket HTTP $code: ${t.message}" else "EdgeTTS error: ${t.message}"
                DiagnosticsLogger.warn("EdgeTTS", msg)
                if (!deferred.isCompleted) {
                    val failure = if (code != null) {
                        HttpStatusException(code, "", msg, t)
                    } else {
                        IllegalStateException(msg, t)
                    }
                    deferred.completeExceptionally(failure)
                }
            }
        }

        val ws = HttpClientProvider.webSocketClient.newWebSocket(request, listener)
        return try {
            withTimeout(28_000L) { deferred.await() }
        } catch (tce: TimeoutCancellationException) {
            throw SocketTimeoutException("EdgeTTS WebSocket timed out after 28s").apply { initCause(tce) }
        } finally {
            runCatching { ws.cancel() }
        }
    }

    fun parseWordBoundaryJson(rawJson: String): List<WordBoundaryMark> {
        val out = mutableListOf<WordBoundaryMark>()
        runCatching {
            val rootEl = LlmTranslationEngine.parseJsonLenient(rawJson.trim()) ?: return out
            if (!rootEl.isJsonObject) return out
            val arr = rootEl.asJsonObject.get("Metadata")?.takeIf { it.isJsonArray }?.asJsonArray ?: return out
            for (el in arr) {
                if (!el.isJsonObject) continue
                val item = el.asJsonObject
                val type = item.get("Type")?.takeIf { it.isJsonPrimitive }?.asString
                if (type != "WordBoundary") continue
                val data = item.get("Data")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                // EdgeTTS returns ticks (100ns units) -> divide by 10_000 for milliseconds
                val offsetMs = (data.get("Offset")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L) / 10_000L
                val durMs = (data.get("Duration")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L) / 10_000L
                val txt = data.get("text")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("Text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                out += WordBoundaryMark(offsetMs, durMs, txt)
            }
        }
        return out
    }

    /**
     * Maps a Flow group's consecutive script lines to exact [startMs, endMs] spans
     * using EdgeTTS WordBoundary timings (falling back gracefully to character proportion).
     * Bounds are strictly monotonic and never throw IllegalArgumentException regardless of boundary jitter.
     */
    fun computeFlowLineTimeSpans(
        lines: List<String>,
        boundaries: List<WordBoundaryMark>,
        totalDurationMs: Long
    ): List<FlowLineSpan> {
        if (lines.isEmpty()) return emptyList()
        val safeTotal = totalDurationMs.coerceAtLeast(lines.size * 200L)
        if (lines.size == 1) return listOf(FlowLineSpan(0, 0L, safeTotal))

        if (boundaries.size >= lines.size) {
            val spans = mutableListOf<FlowLineSpan>()
            var bCursor = 0
            val totalChars = lines.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            var consumedChars = 0
            var prevEnd = 0L
            for ((idx, line) in lines.withIndex()) {
                val startMs = if (idx == 0) 0L else prevEnd
                consumedChars += line.length.coerceAtLeast(1)
                val remainingLines = lines.lastIndex - idx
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
                    val maxAllowed = (safeTotal - remainingLines * 50L).coerceAtLeast(startMs + 1L)
                    val minAllowed = (startMs + 150L).coerceAtMost(maxAllowed)
                    (mark.offsetMs + mark.durationMs).coerceIn(minAllowed, maxAllowed)
                }
                spans += FlowLineSpan(idx, startMs, rawEnd)
                prevEnd = rawEnd
            }
            return spans
        }

        // Fallback: proportional char split with strictly valid bounds
        val totalChars = lines.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
        var cursorMs = 0L
        return lines.mapIndexed { idx, line ->
            val start = cursorMs
            val end = if (idx == lines.lastIndex) {
                safeTotal
            } else {
                val remainingLines = lines.lastIndex - idx
                val maxAllowed = (safeTotal - remainingLines * 50L).coerceAtLeast(start + 1L)
                val minAllowed = (start + 150L).coerceAtMost(maxAllowed)
                val slice = (safeTotal * (line.length.coerceAtLeast(1).toDouble() / totalChars)).toLong().coerceAtLeast(150L)
                (start + slice).coerceIn(minAllowed, maxAllowed)
            }
            cursorMs = end
            FlowLineSpan(idx, start, end)
        }
    }

    private val CONTROL_CHARS = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]""")

    fun sanitizeForEdgeTts(raw: String): String {
        return raw
            .replace(CONTROL_CHARS, " ")
            .replace("\u200B", "")
            .replace("\uFEFF", "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun splitTextByUtf8Bytes(text: String, maxBytes: Int = 2400): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.toByteArray(Charsets.UTF_8).size <= maxBytes) return listOf(clean)

        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var curBytes = 0
        val sentences = clean.split(Regex("""(?<=[။\.!\?])\s*""")).filter { it.isNotBlank() }
        for (sent in sentences) {
            val sentBytes = sent.toByteArray(Charsets.UTF_8).size
            if (curBytes > 0 && curBytes + 1 + sentBytes > maxBytes) {
                out.add(cur.toString().trim())
                cur.setLength(0)
                curBytes = 0
            }
            if (sentBytes <= maxBytes) {
                if (cur.isNotEmpty()) {
                    cur.append(' ')
                    curBytes += 1
                }
                cur.append(sent)
                curBytes += sentBytes
            } else {
                for (ch in sent) {
                    val b = ch.toString().toByteArray(Charsets.UTF_8).size
                    if (curBytes + b > maxBytes && cur.isNotEmpty()) {
                        out.add(cur.toString().trim())
                        cur.setLength(0)
                        curBytes = 0
                    }
                    cur.append(ch)
                    curBytes += b
                }
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString().trim())
        return out.filter { it.isNotBlank() }
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
