package com.jirocap.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PipelineCheckpointStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun atomicSaveLoadUpdateAndClearPreserveCheckpointFields() {
        val dir = tempFolder.newFolder("proj_ckpt")
        val initial = PipelineCheckpointStore.load(dir)
        assertEquals(ProjectPipelineCheckpoint.STAGE_IDLE, initial.stage)
        assertNull(initial.resolvedPortraitEncoding)

        val saved = PipelineCheckpointStore.update(dir) {
            it.copy(
                activePartIndex = 2,
                stage = ProjectPipelineCheckpoint.STAGE_SCRIPT_TRANSLATE,
                scriptBatchScopeHash = "abc123",
                completedScriptBatches = setOf(0, 1, 2),
                resolvedPortraitEncoding = false
            )
        }
        assertEquals(2, saved.activePartIndex)
        assertEquals(false, saved.resolvedPortraitEncoding)

        val reloaded = PipelineCheckpointStore.load(dir)
        assertEquals(2, reloaded.activePartIndex)
        assertEquals(ProjectPipelineCheckpoint.STAGE_SCRIPT_TRANSLATE, reloaded.stage)
        assertEquals(setOf(0, 1, 2), reloaded.completedScriptBatches)
        assertEquals(false, reloaded.resolvedPortraitEncoding)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        PipelineCheckpointStore.clear(dir)
        assertEquals(ProjectPipelineCheckpoint.STAGE_IDLE, PipelineCheckpointStore.load(dir).stage)
    }

    @Test
    fun audioSignatureDistinguishesPartIndexRangeAndFileSize() {
        val dir = tempFolder.newFolder("audio_sig")
        val wav1 = File(dir, "source_speech_part_01.wav").apply { writeBytes(ByteArray(2048)) }
        val wav2 = File(dir, "source_speech_part_02.wav").apply { writeBytes(ByteArray(4096)) }

        val sig1 = PipelineCheckpointStore.buildAudioSignature(0, 0L, 600_000L, wav1)
        val sig2 = PipelineCheckpointStore.buildAudioSignature(1, 600_000L, 1_200_000L, wav2)
        val sig1Changed = PipelineCheckpointStore.buildAudioSignature(0, 0L, 600_000L, wav2)

        assertFalse(sig1 == sig2)
        assertFalse(sig1 == sig1Changed)
    }

    @Test
    fun reconcileCompletedPartsUnmarksMissingOrTruncatedMp4Files() {
        val dir = tempFolder.newFolder("reconcile_parts")
        val partsDir = File(dir, "auto_parts").apply { mkdirs() }

        val part1 = File(partsDir, "part_01.mp4").apply { writeBytes(ByteArray(120_000)) }
        val part2 = File(partsDir, "part_02.mp4").apply { writeBytes(ByteArray(80_000)) }
        val part3Missing = File(partsDir, "part_03.mp4") // does not exist

        PipelineCheckpointStore.save(
            dir,
            ProjectPipelineCheckpoint(
                completedParts = mapOf(
                    0 to CompletedPartRecord(0, part1.absolutePath, part1.length(), 600_000L, 1L),
                    1 to CompletedPartRecord(1, part2.absolutePath, 150_000L, 600_000L, 1L), // size mismatch -> truncated!
                    2 to CompletedPartRecord(2, part3Missing.absolutePath, 100_000L, 600_000L, 1L) // missing!
                )
            )
        )

        val reconciled = PipelineCheckpointStore.reconcileCompletedParts(dir, partsDir)
        assertEquals(setOf(0), reconciled.completedParts.keys)
        assertTrue(PipelineCheckpointStore.isPartOutputVerified(reconciled.completedParts[0], part1))
        assertNull(reconciled.completedParts[1])
        assertFalse(
            PipelineCheckpointStore.isPartOutputVerified(
                CompletedPartRecord(1, part2.absolutePath, 150_000L, 600_000L, 1L),
                part2
            )
        )
    }
}
