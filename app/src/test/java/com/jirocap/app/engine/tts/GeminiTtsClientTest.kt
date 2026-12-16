package com.jirocap.app.engine.tts

import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.ApiKeyRotator
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.engine.audio.AudioPcmDsp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger

class GeminiTtsClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun reset() {
        ApiKeyRotator.clearCooldowns()
    }

    @Test
    fun extractsAudioBase64LenientlyWithTrailingCommasAndSnakeCase() {
        val b64Sample = HttpClientProvider.encodeBase64(ByteArray(400) { 1 })
        val raw = """
            ```json
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "inline_data": {
                          "mimeType": "audio/L16",
                          "data": "$b64Sample",
                        },
                      },
                    ],
                  },
                },
              ],
            }
            ```
        """.trimIndent()
        val extracted = GeminiTtsClient.extractAudioBase64FromResponse(raw)
        assertEquals(b64Sample, extracted)
    }

    @Test
    fun retriesTransientSocketResetWithSingleKeyAndWritesAtomicWav() = runBlocking {
        val dir = tempFolder.newFolder("gemtts")
        val outWav = File(dir, "out.wav")
        val pcm = ByteArray(4800) { (it % 120).toByte() } // 100ms @ 24kHz mono 16-bit
        val b64 = HttpClientProvider.encodeBase64(pcm)
        val settings = AppSettings(
            geminiKeysRaw = "single-key",
            geminiTtsModel = "gemini-3.8-flash-tts"
        )

        val attempts = AtomicInteger(0)
        val http11Flags = mutableListOf<Boolean>()
        val resultFile = GeminiTtsClient.synthesizeToWavInternal(
            text = "မင်္ဂလာပါ",
            voiceName = "Kore",
            settings = settings,
            outputWav = outWav,
            httpExecutor = { _, preferHttp11 ->
                http11Flags += preferHttp11
                if (attempts.getAndIncrement() < 2) {
                    throw SocketException("Connection reset")
                }
                200 to """{"candidates":[{"content":{"parts":[{"inlineData":{"data":"$b64"}}]}}]}"""
            },
            delayFn = {}
        )

        assertEquals(outWav, resultFile)
        assertEquals(3, attempts.get())
        assertEquals(listOf(false, true, true), http11Flags)
        assertTrue(outWav.exists())
        assertEquals(100L, AudioPcmDsp.readWavDurationMs(outWav))
        // No leftover .tmp files
        assertEquals(listOf("out.wav"), dir.list()?.toList())
    }
}
