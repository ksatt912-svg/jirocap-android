package com.jirocap.app.engine.ai

import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.random.Random

enum class HttpFailureKind {
    RATE_LIMIT_429,
    OVERLOAD_503,
    SERVER_ERROR_5XX,
    TRANSIENT_IO,
    AUTH_INVALID_401,
    FORBIDDEN_403,
    BAD_REQUEST_400,
    NOT_FOUND_404,
    EMPTY_OR_MALFORMED,
    FATAL
}

class HttpStatusException(
    val statusCode: Int,
    val responseBody: String = "",
    message: String = "HTTP $statusCode: ${responseBody.take(220)}",
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Centralized retry, exponential backoff + jitter, transient failure classification,
 * and OkHttp connection-pool eviction policy shared across all AI and TTS engines.
 */
object NetworkRetryPolicy {

    private val socketErrorMessageTokens = listOf(
        "connection reset",
        "broken pipe",
        "unexpected end of stream",
        "end of stream",
        "eof",
        "timeout",
        "timed out",
        "connection closed",
        "connection abort",
        "software caused connection abort",
        "failed to connect",
        "stream was reset",
        "websocket closing",
        "websocket closed",
        "unable to resolve host"
    )

    fun isTransientHttpCode(code: Int): Boolean =
        code == 408 || code == 429 || code in 500..599

    fun extractHttpStatusCode(t: Throwable): Int? {
        for (cause in causeChain(t)) {
            if (cause is HttpStatusException) return cause.statusCode
        }
        val msg = causeChain(t).mapNotNull { it.message }.joinToString(" | ")
        val match = Regex("""\bHTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE).find(msg)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun isRateLimit429(code: Int? = null, message: String = ""): Boolean {
        if (code == 429) return true
        return message.contains("429") ||
            message.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
            message.contains("rate limit", ignoreCase = true) ||
            message.contains("too many requests", ignoreCase = true)
    }

    fun isInvalidAuth(code: Int? = null, message: String = ""): Boolean {
        if (code == 401) return true
        return message.contains("HTTP 401", ignoreCase = true) ||
            message.contains("API_KEY_INVALID", ignoreCase = true) ||
            message.contains("invalid api key", ignoreCase = true) ||
            message.contains("unauthorized", ignoreCase = true)
    }

    fun isForbidden403(code: Int? = null, message: String = ""): Boolean {
        if (isInvalidAuth(code, message)) return false
        if (code == 403) return true
        return message.contains("403") || message.contains("Forbidden", ignoreCase = true)
    }

    fun isModelUnsupportedOr404(code: Int? = null, message: String = ""): Boolean {
        if (code == 404) return true
        return message.contains("HTTP 404", ignoreCase = true) ||
            message.contains("no longer available", ignoreCase = true) ||
            message.contains("not found", ignoreCase = true) ||
            message.contains("does not exist", ignoreCase = true) ||
            message.contains("model_not_found", ignoreCase = true)
    }

    fun isJsonModeRejected400(code: Int? = null, message: String = ""): Boolean {
        val is400 = code == 400 || message.contains("HTTP 400", ignoreCase = true)
        if (!is400) return false
        return message.contains("response_mime_type", ignoreCase = true) ||
            message.contains("responseMimeType", ignoreCase = true) ||
            message.contains("json mode", ignoreCase = true) ||
            message.contains("JSON mode is not enabled", ignoreCase = true) ||
            message.contains("Developer instruction", ignoreCase = true) ||
            message.contains("application/json", ignoreCase = true)
    }

    fun isConnectionResetOrIo(t: Throwable): Boolean {
        for (cause in causeChain(t)) {
            when (cause) {
                is SocketException,
                is SocketTimeoutException,
                is EOFException,
                is ConnectException,
                is UnknownHostException,
                is SSLException,
                is ProtocolException,
                is IOException -> return true
            }
            val msg = cause.message?.lowercase().orEmpty()
            if (socketErrorMessageTokens.any { msg.contains(it) }) return true
        }
        return false
    }

    fun classifyFailure(t: Throwable): HttpFailureKind {
        val code = extractHttpStatusCode(t)
        val combinedMsg = causeChain(t).mapNotNull { it.message }.joinToString(" | ")
        return when {
            isInvalidAuth(code, combinedMsg) -> HttpFailureKind.AUTH_INVALID_401
            isForbidden403(code, combinedMsg) -> HttpFailureKind.FORBIDDEN_403
            isModelUnsupportedOr404(code, combinedMsg) -> HttpFailureKind.NOT_FOUND_404
            code == 400 || combinedMsg.contains("HTTP 400", ignoreCase = true) -> HttpFailureKind.BAD_REQUEST_400
            isRateLimit429(code, combinedMsg) -> HttpFailureKind.RATE_LIMIT_429
            code == 503 || combinedMsg.contains("503") || combinedMsg.contains("UNAVAILABLE", ignoreCase = true) ->
                HttpFailureKind.OVERLOAD_503
            code == 408 -> HttpFailureKind.TRANSIENT_IO
            code != null && code in 500..599 -> HttpFailureKind.SERVER_ERROR_5XX
            isConnectionResetOrIo(t) -> HttpFailureKind.TRANSIENT_IO
            combinedMsg.contains("empty audio", ignoreCase = true) ||
                combinedMsg.contains("invalid json", ignoreCase = true) ||
                combinedMsg.contains("malformed", ignoreCase = true) -> HttpFailureKind.EMPTY_OR_MALFORMED
            else -> HttpFailureKind.FATAL
        }
    }

    fun isRetryable(kind: HttpFailureKind): Boolean = when (kind) {
        HttpFailureKind.RATE_LIMIT_429,
        HttpFailureKind.OVERLOAD_503,
        HttpFailureKind.SERVER_ERROR_5XX,
        HttpFailureKind.TRANSIENT_IO -> true
        else -> false
    }

    fun computeBackoffDelayMs(
        attemptIndex: Int,
        baseDelayMs: Long = 800L,
        maxDelayMs: Long = 10_000L,
        jitterFactor: Double = 0.25,
        random: Random = Random.Default
    ): Long {
        val safeBase = baseDelayMs.coerceAtLeast(1L)
        val safeMax = maxDelayMs.coerceAtLeast(safeBase)
        val exponent = attemptIndex.coerceIn(0, 10)
        val raw = min(safeMax.toDouble(), safeBase.toDouble() * 2.0.pow(exponent))
        val safeJitter = jitterFactor.coerceIn(0.0, 0.5)
        if (safeJitter <= 0.0) return raw.roundToLong().coerceIn(safeBase, safeMax)
        val delta = raw * safeJitter
        val jittered = raw - delta + (random.nextDouble() * 2.0 * delta)
        return jittered.roundToLong().coerceIn(safeBase / 2L, safeMax)
    }

    suspend fun <T> retrySuspendWithBackoff(
        tag: String,
        maxAttempts: Int = 4,
        baseDelayMs: Long = 800L,
        maxDelayMs: Long = 10_000L,
        jitterFactor: Double = 0.25,
        evictPoolsOnSocketError: Boolean = true,
        shouldRetry: (Throwable, HttpFailureKind) -> Boolean = { _, kind -> isRetryable(kind) },
        onBeforeRetry: suspend (attempt: Int, error: Throwable, kind: HttpFailureKind, delayMs: Long) -> Unit = { _, _, _, _ -> },
        delayFn: suspend (Long) -> Unit = { delay(it) },
        pauseAwaitFn: suspend () -> Unit = { TaskPauseController.awaitIfPaused() },
        evictPoolsFn: () -> Unit = { HttpClientProvider.evictAllPools() },
        block: suspend (attempt: Int) -> T
    ): T {
        val attempts = maxAttempts.coerceAtLeast(1)
        var lastLoggedKey = ""
        for (attempt in 0 until attempts) {
            pauseAwaitFn()
            try {
                return block(attempt)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val kind = classifyFailure(t)
                if (attempt + 1 >= attempts || !shouldRetry(t, kind)) {
                    throw t
                }
                val isSocketErr = kind == HttpFailureKind.TRANSIENT_IO || isConnectionResetOrIo(t)
                if (evictPoolsOnSocketError && isSocketErr) {
                    runCatching { evictPoolsFn() }
                }
                val delayMs = computeBackoffDelayMs(
                    attemptIndex = attempt,
                    baseDelayMs = baseDelayMs,
                    maxDelayMs = maxDelayMs,
                    jitterFactor = jitterFactor
                )
                val logKey = "$tag|$kind|${t.message?.take(60)}"
                if (logKey != lastLoggedKey || attempt == 0) {
                    lastLoggedKey = logKey
                    DiagnosticsLogger.warn(
                        tag,
                        "Attempt ${attempt + 1}/$attempts failed ($kind), retrying in ${delayMs}ms" +
                            if (isSocketErr && evictPoolsOnSocketError) " [pools evicted]" else "",
                        t
                    )
                }
                onBeforeRetry(attempt, t, kind, delayMs)
                delayFn(delayMs)
                pauseAwaitFn()
            }
        }
        error("Unreachable retry loop end for $tag")
    }

    private fun causeChain(t: Throwable): List<Throwable> {
        val list = ArrayList<Throwable>(6)
        var cur: Throwable? = t
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur) && list.size < 12) {
            list += cur
            cur = cur.cause
        }
        return list
    }
}
