package com.jirocap.app.engine.video

import com.jirocap.app.data.local.AntiHashFilterMode
import com.jirocap.app.data.local.FairUseConfig
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.util.InsufficientStorageException
import com.jirocap.app.util.StoragePreflightChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs

class RenderAndMergeHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun dubbingPartRangeClipsTimelineToActivePartAndShiftsCuesToZero() {
        val fullMovieMs = 76L * 60_000L // 76 minutes
        val segs = listOf(
            SegmentEntity(
                id = "s_part1",
                projectId = "p1",
                orderIndex = 0,
                startMs = 10_000L,
                endMs = 14_000L,
                burmeseText = "Part 1 line",
                ttsAudioPath = "/tmp/s1.wav"
            ),
            SegmentEntity(
                id = "s_part2_a",
                projectId = "p1",
                orderIndex = 1,
                startMs = 605_000L,
                endMs = 609_000L,
                burmeseText = "Part 2 first",
                ttsAudioPath = "/tmp/s2a.wav"
            ),
            SegmentEntity(
                id = "s_part2_b",
                projectId = "p1",
                orderIndex = 2,
                startMs = 1_190_000L,
                endMs = 1_195_000L,
                burmeseText = "Part 2 last",
                ttsAudioPath = "/tmp/s2b.wav"
            )
        )

        val plan = FairUseTimelinePlanner.buildPlan(
            mode = WorkflowMode.DUBBING,
            segments = segs,
            fairUse = FairUseConfig(enabled = false),
            freezeSpotsMs = emptyList(),
            sourceDurationMs = fullMovieMs,
            partRangeMs = 600_000L to 1_200_000L
        )

        assertEquals(1, plan.clips.size)
        val clip = plan.clips.single()
        assertEquals(600_000L, clip.srcStartMs)
        assertEquals(1_200_000L, clip.srcEndMs)
        assertEquals(0L, clip.outStartMs)
        assertEquals(600_000L, clip.outEndMs)
        assertEquals(600_000L, plan.totalOutputDurationMs)

        // Only Part 2 cues remain, shifted to 0-relative time
        assertEquals(2, plan.audioCues.size)
        assertEquals("s_part2_a", plan.audioCues[0].segmentId)
        assertEquals(5_000L, plan.audioCues[0].outStartMs)
        assertEquals(9_000L, plan.audioCues[0].outEndMs)
        assertEquals(590_000L, plan.audioCues[1].outStartMs)
        assertEquals(595_000L, plan.audioCues[1].outEndMs)

        assertEquals(2, plan.subtitleCues.size)
        assertEquals(5_000_000L, plan.subtitleCues[0].startUs)
        assertEquals(9_000_000L, plan.subtitleCues[0].endUs)
    }

    @Test
    fun partitionClipsSplitsOversizedSingleMoveClipCleanly() {
        val single25MinClip = PlannedVideoClip(
            kind = PlannedClipKind.MOVE,
            srcStartMs = 0L,
            srcEndMs = 1_500_000L,
            outStartMs = 0L,
            outEndMs = 1_500_000L,
            videoSpeed = 1.0f
        )
        val chunks = RenderEngine.partitionClipsIntoChunks(listOf(single25MinClip))
        assertEquals(3, chunks.size)
        assertEquals(0L, chunks[0].single().outStartMs)
        assertEquals(600_000L, chunks[0].single().outEndMs)
        assertEquals(600_000L, chunks[1].single().outStartMs)
        assertEquals(1_200_000L, chunks[1].single().outEndMs)
        assertEquals(1_200_000L, chunks[2].single().outStartMs)
        assertEquals(1_500_000L, chunks[2].single().outEndMs)
        assertEquals(1_500_000L, chunks[2].single().srcEndMs)
    }

    @Test
    fun mp4MergerPreventsCumulativeAvDriftAndDetectsOrientationMismatch() {
        val aacFrameUs = 21_333L
        var vOff = 0L
        var aOff = 0L
        // Simulate 12 consecutive 10-minute chunks where each chunk's audio ends +18ms past video
        repeat(12) {
            val chunkVideoDur = 600_000_000L
            val lastAudioEnd = aOff + chunkVideoDur + 18_000L
            val next = Mp4LosslessMerger.computeNextChunkOffsets(
                videoOffsetUs = vOff,
                audioOffsetUs = aOff,
                chunkVideoDurUs = chunkVideoDur,
                lastWrittenAudioEndUs = lastAudioEnd,
                audioFrameUs = aacFrameUs
            )
            vOff = next.nextVideoOffsetUs
            aOff = next.nextAudioOffsetUs
            assertTrue(
                "A/V drift exceeded 1 AAC frame: |${aOff - vOff}| > $aacFrameUs",
                abs(aOff - vOff) <= aacFrameUs
            )
        }

        val ref = ChunkTrackSignature(width = 720, height = 1280, orientationDegrees = 0, sampleRate = 48_000, channelCount = 1)
        val same = ChunkTrackSignature(width = 720, height = 1280, orientationDegrees = 0, sampleRate = 48_000, channelCount = 1)
        Mp4LosslessMerger.validateTrackCompatibility(ref, same, chunkIndex = 1)

        val mismatched = ChunkTrackSignature(width = 1280, height = 720, orientationDegrees = 90, sampleRate = 48_000, channelCount = 1)
        var threw = false
        try {
            Mp4LosslessMerger.validateTrackCompatibility(ref, mismatched, chunkIndex = 1)
        } catch (e: IllegalStateException) {
            threw = e.message.orEmpty().contains("track mismatch")
        }
        assertTrue(threw)
    }

    @Test
    fun storagePreflightEstimatesAndFailsFastWhenSpaceIsInsufficient() {
        val dir = tempFolder.newFolder("storage_test")
        val f1 = File(dir, "part1.mp4").apply { writeBytes(ByteArray(1024 * 1024)) }
        val f2 = File(dir, "part2.mp4").apply { writeBytes(ByteArray(1024 * 1024)) }

        val mergeReq = StoragePreflightChecker.estimateMergeRequiredBytes(listOf(f1, f2))
        assertTrue(mergeReq > 2L * 1024L * 1024L + StoragePreflightChecker.SAFETY_MARGIN_BYTES)

        val okRes = StoragePreflightChecker.checkSpace(dir, mergeReq, "Merge") { mergeReq + 50_000_000L }
        assertTrue(okRes.ok)

        val lowRes = StoragePreflightChecker.checkSpace(dir, mergeReq, "Merge") { 10L * 1024L * 1024L }
        assertFalse(lowRes.ok)

        var threwStorage = false
        try {
            StoragePreflightChecker.requireSpace(dir, mergeReq, "Merge") { 10L * 1024L * 1024L }
        } catch (e: InsufficientStorageException) {
            threwStorage = e.message.orEmpty().contains("Insufficient storage")
        }
        assertTrue(threwStorage)
    }

    @Test
    fun renderEffectBuilderAttachesAntiHashFilterWhenEnabledAndSkipsWhenOff() {
        val subtleCfg = RenderConfigEntity(projectId = "p1", antiHashFilterId = AntiHashFilterMode.SUBTLE.id)
        val subtleEffects = RenderEffectBuilder.buildClipVideoEffects(subtleCfg, srcW = 1280, srcH = 720)
        assertTrue(
            "Expected AntiHashFilterGlEffect when SUBTLE mode is active",
            subtleEffects.any { it is AntiHashFilterGlEffect }
        )

        val offCfg = subtleCfg.copy(antiHashFilterId = AntiHashFilterMode.OFF.id)
        val offEffects = RenderEffectBuilder.buildClipVideoEffects(offCfg, srcW = 1280, srcH = 720)
        assertFalse(
            "Expected no AntiHashFilterGlEffect when OFF mode is selected",
            offEffects.any { it is AntiHashFilterGlEffect }
        )
    }
}
