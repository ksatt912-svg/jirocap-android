package com.jirocap.app.engine.video

import com.jirocap.app.data.local.FairUseConfig
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.WorkflowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToLong

class FairUseTimelinePlannerTest {

    private fun sampleSegments(): List<SegmentEntity> = listOf(
        SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 0L, endMs = 10_000L, ttsAudioPath = "/tmp/a.wav", ttsDurationMs = 9_000L, burmeseText = "Line 1"),
        SegmentEntity(projectId = "p1", orderIndex = 1, startMs = 10_000L, endMs = 20_000L, ttsAudioPath = "/tmp/b.wav", ttsDurationMs = 8_500L, burmeseText = "Line 2")
    )

    @Test
    fun dubbingModeLocksTimelineOneToOneWithZeroFreezeClips() {
        val plan = FairUseTimelinePlanner.buildPlan(
            mode = WorkflowMode.DUBBING,
            segments = sampleSegments(),
            fairUse = FairUseConfig(enabled = true, keepPercent = 55, autoFreezeEnabled = true),
            freezeSpotsMs = listOf(5_000L, 15_000L),
            sourceDurationMs = 20_000L
        )
        assertEquals(0, plan.freezeCount)
        assertTrue(plan.clips.all { it.kind == PlannedClipKind.MOVE && it.videoSpeed == 1.0f })
        assertEquals(20_000L, plan.totalOutputDurationMs)
    }

    @Test
    fun fairUse55PercentAutoFreezeOffProduces1500msPiecesWithNoFreeze() {
        val plan = FairUseTimelinePlanner.buildPlan(
            mode = WorkflowMode.ORIGINAL_RECAP,
            segments = sampleSegments(),
            fairUse = FairUseConfig(enabled = true, pieceDurationMs = 1500L, keepPercent = 55, autoFreezeEnabled = false),
            freezeSpotsMs = listOf(3_000L, 14_000L),
            sourceDurationMs = 20_000L
        )
        assertEquals(0, plan.freezeCount)
        assertTrue(plan.clips.isNotEmpty())
        assertTrue(plan.clips.all { it.srcEndMs > it.srcStartMs && it.outEndMs > it.outStartMs })
        assertTrue("Kept percent should be <= 75%, got ${plan.actualKeepPercent}", plan.actualKeepPercent <= 75f)
    }

    @Test
    fun fairUseAutoFreezeOnInsertsFreezeZoomAndCapsSlowMo() {
        val plan = FairUseTimelinePlanner.buildPlan(
            mode = WorkflowMode.RECAP_TRANSLATE,
            segments = sampleSegments(),
            fairUse = FairUseConfig(enabled = true, pieceDurationMs = 1500L, keepPercent = 55, autoFreezeEnabled = true),
            freezeSpotsMs = listOf(2_500L, 7_000L, 12_500L, 17_000L),
            sourceDurationMs = 20_000L
        )
        assertTrue("Expected freeze zoom clips when autoFreezeEnabled=true", plan.freezeCount > 0)
        assertTrue(plan.clips.all { it.outEndMs > it.outStartMs })
        assertTrue(plan.clips.filter { it.kind == PlannedClipKind.FREEZE_ZOOM }.all { it.freezeZoomEnd > it.freezeZoomStart })
    }

    @Test
    fun localRecapSmartSyncCapsSpeedUpAtOnePointTwoFiveX() {
        val fastSeg = listOf(
            SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 0L, endMs = 10_000L, ttsAudioPath = "/tmp/a.wav", ttsDurationMs = 4_000L, burmeseText = "Short line")
        )
        val plan = FairUseTimelinePlanner.buildPlan(
            mode = WorkflowMode.RECAP_TRANSLATE,
            segments = fastSeg,
            fairUse = FairUseConfig(enabled = false),
            freezeSpotsMs = emptyList(),
            sourceDurationMs = 10_000L
        )
        assertTrue(plan.clips.all { it.videoSpeed <= 1.26f })
        assertEquals(4_000L, plan.totalOutputDurationMs)
    }

    @Test
    fun longNarrationOverShortSourcePreservesExactAvSyncAndBounds() {
        val segs = listOf(
            SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 0L, endMs = 3_000L, ttsAudioPath = "/tmp/a.wav", ttsDurationMs = 12_345L, burmeseText = "Very long narration 1"),
            SegmentEntity(projectId = "p1", orderIndex = 1, startMs = 3_000L, endMs = 5_100L, ttsAudioPath = "/tmp/b.wav", ttsDurationMs = 6_111L, burmeseText = "Very long narration 2")
        )
        val configs = listOf(
            FairUseConfig(enabled = true, keepPercent = 55, autoFreezeEnabled = false),
            FairUseConfig(enabled = true, keepPercent = 55, autoFreezeEnabled = true),
            FairUseConfig(enabled = false, autoFreezeEnabled = false),
            FairUseConfig(enabled = false, autoFreezeEnabled = true)
        )
        for (cfg in configs) {
            val plan = FairUseTimelinePlanner.buildPlan(
                mode = WorkflowMode.ORIGINAL_RECAP,
                segments = segs,
                fairUse = cfg,
                freezeSpotsMs = listOf(1_500L, 4_000L),
                sourceDurationMs = 5_100L
            )
            assertEquals("Total duration must match narration sum for $cfg", 12_345L + 6_111L, plan.totalOutputDurationMs)
            assertEquals(12_345L, plan.audioCues[0].outEndMs - plan.audioCues[0].outStartMs)
            assertEquals(6_111L, plan.audioCues[1].outEndMs - plan.audioCues[1].outStartMs)
            for (clip in plan.clips) {
                assertTrue("srcEndMs must stay <= sourceDurationMs", clip.srcEndMs <= 5_100L)
                assertTrue("srcEndMs > srcStartMs", clip.srcEndMs > clip.srcStartMs)
                if (clip.kind == PlannedClipKind.MOVE) {
                    val expectedOut = ((clip.srcEndMs - clip.srcStartMs).toDouble() / clip.videoSpeed.toDouble()).roundToLong()
                    val actualOut = clip.outEndMs - clip.outStartMs
                    assertTrue(
                        "MOVE clip speed/duration desync: expected=$expectedOut actual=$actualOut speed=${clip.videoSpeed}",
                        abs(expectedOut - actualOut) <= 2L
                    )
                }
            }
        }
    }

    @Test
    fun renderEngineChunksLargeClipListsWithoutDroppingClips() {
        val clips = (0 until 250).map { i ->
            PlannedVideoClip(
                kind = PlannedClipKind.MOVE,
                srcStartMs = i * 1000L,
                srcEndMs = (i + 1) * 1000L,
                outStartMs = i * 1000L,
                outEndMs = (i + 1) * 1000L,
                videoSpeed = 1.0f
            )
        }
        val chunks = RenderEngine.partitionClipsIntoChunks(clips)
        assertEquals(3, chunks.size)
        assertEquals(250, chunks.sumOf { it.size })
    }
}
