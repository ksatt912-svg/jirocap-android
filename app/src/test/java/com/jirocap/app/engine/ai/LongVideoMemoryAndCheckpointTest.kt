package com.jirocap.app.engine.ai

import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.ContinuityState
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioPcmDsp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class LongVideoMemoryAndCheckpointTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun ocrScanRangeNormalizesAndClampsToPartBounds() {
        assertEquals(600_000L to 1_200_000L, VideoOcrEngine.normalizeOcrScanRange(4_500_000L, 600_000L, 1_200_000L))
        assertEquals(0L to 600_000L, VideoOcrEngine.normalizeOcrScanRange(600_000L, -500L, 900_000L))
        assertEquals(500_000L to 500_000L, VideoOcrEngine.normalizeOcrScanRange(500_000L, 600_000L, 700_000L))
    }

    @Test
    fun dubbingDiarizationCapsWindowSizeRetriesEmptyJsonAndResumesFromCheckpoint() = runBlocking {
        assertTrue(DubbingStudioEngine.MAX_INLINE_AUDIO_BYTES <= 3_500_000L)
        assertEquals(105_000L, DubbingStudioEngine.AUDIO_WINDOW_MS)

        val workDir = tempFolder.newFolder("diarize_test")
        // Create a 220-second mono 16kHz WAV (~7.04 MB -> exceeds 3.5 MB & 105s window)
        val wavFile = File(workDir, "speech.wav")
        val sr = 16_000
        AudioPcmDsp.writeWavMono(ShortArray(sr * 220) { 120 }, sr, wavFile)

        val segs = listOf(
            SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 5_000L, endMs = 8_000L, originalText = "Hello"),
            SegmentEntity(projectId = "p1", orderIndex = 1, startMs = 120_000L, endMs = 124_000L, originalText = "Wait!"),
            SegmentEntity(projectId = "p1", orderIndex = 2, startMs = 216_000L, endMs = 219_000L, originalText = "Run!")
        )

        val callCount = AtomicInteger(0)
        val maxMediaBytesObserved = mutableListOf<Int>()
        val settings = AppSettings(geminiKeysRaw = "k1")

        // First run: window 0 retries empty JSON once and succeeds; window 1 throws simulated network failure
        var failedFirstRun = false
        try {
            DubbingStudioEngine.diarizeWithAudioInternal(
                segments = segs,
                audioChunkFile = wavFile,
                settings = settings,
                workDir = workDir,
                generateTextFn = { _, _, media ->
                    media.forEach { m ->
                        val decoded = HttpClientProvider.decodeBase64(m.base64Data)
                        maxMediaBytesObserved += decoded.size
                    }
                    when (callCount.getAndIncrement()) {
                        0 -> "" // empty JSON -> triggers automatic retry on window 0
                        1 -> """{"lines":[{"id":"0","speaker":"Hero","gender":"male"}]}"""
                        else -> throw IllegalStateException("Simulated crash on window 1")
                    }
                }
            )
        } catch (_: IllegalStateException) {
            failedFirstRun = true
        }
        assertTrue(failedFirstRun)
        assertTrue(maxMediaBytesObserved.all { it <= DubbingStudioEngine.MAX_INLINE_AUDIO_BYTES })

        // Second run: window 0 is resumed from disk checkpoint (NOT re-called!), only windows 1 & 2 call LLM
        val resumedCalls = AtomicInteger(0)
        val (cast, lineMap) = DubbingStudioEngine.diarizeWithAudioInternal(
            segments = segs,
            audioChunkFile = wavFile,
            settings = settings,
            workDir = workDir,
            generateTextFn = { prompt, _, _ ->
                resumedCalls.incrementAndGet()
                when {
                    prompt.contains("[1]") -> """{"lines":[{"id":"1","speaker":"Heroine","gender":"female"}]}"""
                    prompt.contains("[2]") -> """{"lines":[{"id":"2","speaker":"Hero","gender":"male"}]}"""
                    else -> error("Window 0 should have been resumed from checkpoint!")
                }
            }
        )
        assertEquals(2, resumedCalls.get())
        assertEquals(3, lineMap.size)
        assertEquals("male", lineMap[0]?.gender)
        assertEquals("female", lineMap[1]?.gender)
        assertEquals("male", lineMap[2]?.gender)
        assertEquals(2, cast.size)
    }

    @Test
    fun originalRecapCheckpointsSaveAndLoadAtomically() {
        val dir = tempFolder.newFolder("recap_ckpt")
        val beat = SegmentEntity(
            projectId = "p1",
            orderIndex = 0,
            beatId = "B001",
            startMs = 0L,
            endMs = 4_000L,
            dialogueMeaning = "Hero enters",
            status = SegmentStatus.TRANSLATED.name
        )
        val clipRes = Stage1ClipResult(
            beats = listOf(beat),
            characters = listOf(Stage1ClipCharacter("CHAR_001", "Lin", "hero", "black robe"))
        )
        OriginalRecapEngine.saveStage1ClipCheckpoint(dir, 0, clipRes)
        val loadedClip = OriginalRecapEngine.loadStage1ClipCheckpoint(dir, 0)
        assertNotNull(loadedClip)
        assertEquals("B001", loadedClip!!.beats.first().beatId)

        val stage23 = Stage23Checkpoint(
            allBeats = listOf(beat),
            cast = listOf(CastCharacter("P001", "Lin", "လင်", gender = "male"))
        )
        OriginalRecapEngine.saveStage23Checkpoint(dir, stage23)
        val loaded23 = OriginalRecapEngine.loadStage23Checkpoint(dir)
        assertNotNull(loaded23)
        assertEquals("လင်", loaded23!!.cast.first().nameMy)

        val stage4 = Stage4BatchCheckpoint(
            units = mapOf("B001" to "လင်က ဝင်လာတယ်။"),
            statuses = mapOf("B001" to SegmentStatus.TRANSLATED.name),
            nextContinuityState = ContinuityState(recap = "Lin entered", endState = "In hall"),
            tailText = "လင်က ဝင်လာတယ်။"
        )
        OriginalRecapEngine.saveStage4BatchCheckpoint(dir, 0, stage4)
        val loaded4 = OriginalRecapEngine.loadStage4BatchCheckpoint(dir, 0)
        assertNotNull(loaded4)
        assertEquals("လင်က ဝင်လာတယ်။", loaded4!!.units["B001"])
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }
}
