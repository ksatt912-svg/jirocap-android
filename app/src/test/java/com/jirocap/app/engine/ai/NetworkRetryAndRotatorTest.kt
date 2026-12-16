package com.jirocap.app.engine.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class NetworkRetryAndRotatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun reset() {
        ApiKeyRotator.clearCooldowns()
    }

    @Test
    fun classifiesHttpAndSocketFailuresAccurately() {
        assertEquals(
            HttpFailureKind.RATE_LIMIT_429,
            NetworkRetryPolicy.classifyFailure(HttpStatusException(429, "RESOURCE_EXHAUSTED"))
        )
        assertEquals(
            HttpFailureKind.OVERLOAD_503,
            NetworkRetryPolicy.classifyFailure(HttpStatusException(503, "UNAVAILABLE"))
        )
        assertEquals(
            HttpFailureKind.SERVER_ERROR_5XX,
            NetworkRetryPolicy.classifyFailure(HttpStatusException(502, "Bad Gateway"))
        )
        assertEquals(
            HttpFailureKind.TRANSIENT_IO,
            NetworkRetryPolicy.classifyFailure(SocketException("Connection reset"))
        )
        assertEquals(
            HttpFailureKind.TRANSIENT_IO,
            NetworkRetryPolicy.classifyFailure(
                IllegalStateException("EdgeTTS error: Connection reset", SocketException("Connection reset"))
            )
        )
        assertEquals(
            HttpFailureKind.TRANSIENT_IO,
            NetworkRetryPolicy.classifyFailure(SocketTimeoutException("Read timed out"))
        )
        assertEquals(
            HttpFailureKind.TRANSIENT_IO,
            NetworkRetryPolicy.classifyFailure(EOFException("Unexpected end of stream"))
        )
        assertEquals(
            HttpFailureKind.AUTH_INVALID_401,
            NetworkRetryPolicy.classifyFailure(HttpStatusException(401, "API_KEY_INVALID"))
        )
        assertEquals(
            HttpFailureKind.FORBIDDEN_403,
            NetworkRetryPolicy.classifyFailure(HttpStatusException(403, "Forbidden"))
        )
        assertEquals(
            HttpFailureKind.NOT_FOUND_404,
            NetworkRetryPolicy.classifyFailure(HttpStatusException(404, "model not found"))
        )
        assertTrue(
            NetworkRetryPolicy.isJsonModeRejected400(
                400,
                "JSON mode is not enabled for this model / response_mime_type"
            )
        )
        assertFalse(NetworkRetryPolicy.isJsonModeRejected400(400, "Prompt too long"))
    }

    @Test
    fun backoffGrowsExponentiallyWithinBounds() {
        val d0 = NetworkRetryPolicy.computeBackoffDelayMs(0, baseDelayMs = 1000L, maxDelayMs = 5000L, jitterFactor = 0.0)
        val d1 = NetworkRetryPolicy.computeBackoffDelayMs(1, baseDelayMs = 1000L, maxDelayMs = 5000L, jitterFactor = 0.0)
        val d2 = NetworkRetryPolicy.computeBackoffDelayMs(2, baseDelayMs = 1000L, maxDelayMs = 5000L, jitterFactor = 0.0)
        val d3 = NetworkRetryPolicy.computeBackoffDelayMs(3, baseDelayMs = 1000L, maxDelayMs = 5000L, jitterFactor = 0.0)
        assertEquals(1000L, d0)
        assertEquals(2000L, d1)
        assertEquals(4000L, d2)
        assertEquals(5000L, d3)

        val jittered = NetworkRetryPolicy.computeBackoffDelayMs(
            attemptIndex = 1,
            baseDelayMs = 1000L,
            maxDelayMs = 5000L,
            jitterFactor = 0.25,
            random = Random(42)
        )
        assertTrue(jittered in 1500L..2500L)
    }

    @Test
    fun retryPolicyRetriesSocketErrorsEvictsPoolsAndSkipsFatalErrors() = runBlocking {
        val attempts = AtomicInteger(0)
        val evictions = AtomicInteger(0)
        val delays = mutableListOf<Long>()

        val result = NetworkRetryPolicy.retrySuspendWithBackoff(
            tag = "TestRetry",
            maxAttempts = 4,
            baseDelayMs = 100L,
            maxDelayMs = 500L,
            delayFn = { delays += it },
            pauseAwaitFn = {},
            evictPoolsFn = { evictions.incrementAndGet() }
        ) { attempt ->
            attempts.incrementAndGet()
            if (attempt < 2) throw SocketException("Connection reset")
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(3, attempts.get())
        assertEquals(2, evictions.get())
        assertEquals(2, delays.size)

        // Non-retryable 401 should fail immediately on attempt 1
        val authAttempts = AtomicInteger(0)
        var caughtAuth = false
        try {
            NetworkRetryPolicy.retrySuspendWithBackoff(
                tag = "TestAuth",
                maxAttempts = 4,
                delayFn = {},
                pauseAwaitFn = {},
                evictPoolsFn = {}
            ) {
                authAttempts.incrementAndGet()
                throw HttpStatusException(401, "API_KEY_INVALID")
            }
        } catch (_: HttpStatusException) {
            caughtAuth = true
        }
        assertTrue(caughtAuth)
        assertEquals(1, authAttempts.get())

        // CancellationException must pass through without retrying
        val cancelAttempts = AtomicInteger(0)
        var caughtCancel = false
        try {
            NetworkRetryPolicy.retrySuspendWithBackoff(
                tag = "TestCancel",
                maxAttempts = 4,
                delayFn = {},
                pauseAwaitFn = {},
                evictPoolsFn = {}
            ) {
                cancelAttempts.incrementAndGet()
                throw CancellationException("cancelled")
            }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertEquals(1, cancelAttempts.get())
    }

    @Test
    fun rotatorComputesEarliestWaitAndSeparates403From401() {
        val keys = listOf("K1", "K2")
        val now = 1_000_000L
        assertEquals(0L, ApiKeyRotator.earliestWaitMs(keys, model = "gemini-3.5-flash-lite", nowMs = now))

        ApiKeyRotator.markRateLimited("K1", model = "gemini-3.5-flash-lite", cooldownMs = 5_000L, nowMs = now)
        // K2 is still ready -> earliest wait is 0
        assertEquals(0L, ApiKeyRotator.earliestWaitMs(keys, model = "gemini-3.5-flash-lite", nowMs = now + 100L))

        ApiKeyRotator.markRateLimited("K2", model = "gemini-3.5-flash-lite", cooldownMs = 3_000L, nowMs = now)
        // Both cooled down -> earliest wait matches K2 remaining (3000 - 500 = 2500ms)
        assertEquals(2_500L, ApiKeyRotator.earliestWaitMs(keys, model = "gemini-3.5-flash-lite", nowMs = now + 500L))
        assertFalse(ApiKeyRotator.hasReadyKey(keys, model = "gemini-3.5-flash-lite", nowMs = now + 500L))

        // 403 on model A does not poison model B, and does not apply 1-hour global ban
        ApiKeyRotator.markForbidden("K1", model = "gemini-3.8-flash", cooldownMs = 120_000L, nowMs = now)
        assertEquals(0L, ApiKeyRotator.earliestWaitMs(listOf("K1"), model = "gemini-4-hydrogen", nowMs = now + 100L))
        assertEquals(119_900L, ApiKeyRotator.earliestWaitMs(listOf("K1"), model = "gemini-3.8-flash", nowMs = now + 100L))
        // After 5 min, 403 expires, unlike 1h markInvalid
        ApiKeyRotator.markInvalid("K2", nowMs = now)
        assertTrue(ApiKeyRotator.effectiveCooldownUntil("K2") >= now + 3_500_000L)
    }

    @Test
    fun atomicFileWriteAndBase64HelpersWorkCleanly() {
        val dir = tempFolder.newFolder("atomic")
        val target = File(dir, "sample.bin")
        val payload = "hello-jirocap-atomic".toByteArray()

        HttpClientProvider.writeBytesAtomically(target, payload)
        assertTrue(target.exists())
        assertArrayEquals(payload, target.readBytes())
        // No leftover .tmp files
        assertEquals(listOf("sample.bin"), dir.list()?.toList())

        val b64 = HttpClientProvider.encodeBase64(payload)
        assertArrayEquals(payload, HttpClientProvider.decodeBase64(b64))
    }
}
