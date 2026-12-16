package com.jirocap.app.domain

import com.google.gson.Gson
import com.jirocap.app.engine.ai.HttpClientProvider
import java.io.File

data class CompletedPartRecord(
    val partIndex: Int,
    val filePath: String,
    val fileSizeBytes: Long,
    val durationMs: Long = 0L,
    val verifiedAtMs: Long = 0L
)

data class ProjectPipelineCheckpoint(
    val activePartIndex: Int? = null,
    val stage: String = STAGE_IDLE,
    val sourceAudioSignature: String = "",
    val scriptBatchScopeHash: String = "",
    val completedScriptBatches: Set<Int> = emptySet(),
    val resolvedPortraitEncoding: Boolean? = null,
    val completedParts: Map<Int, CompletedPartRecord> = emptyMap(),
    val updatedAtMs: Long = 0L
) {
    companion object {
        const val STAGE_IDLE = "IDLE"
        const val STAGE_EXTRACT = "EXTRACT"
        const val STAGE_SCRIPT_DIARIZE = "SCRIPT_DIARIZE"
        const val STAGE_SCRIPT_TRANSLATE = "SCRIPT_TRANSLATE"
        const val STAGE_TTS = "TTS"
        const val STAGE_RENDER = "RENDER"
        const val STAGE_MERGE = "MERGE"
        const val STAGE_DONE = "DONE"
    }
}

/**
 * Atomic disk checkpoint store (`checkpoint.json` written via `.tmp` + rename) per project.
 * Tracks active part/stage, source audio provenance signature, incrementally persisted LLM
 * script batches, locked portrait-encoding preference across 10-min parts, and verified
 * completed part MP4s.
 */
object PipelineCheckpointStore {
    private val gson = Gson()
    private const val CHECKPOINT_FILE_NAME = "checkpoint.json"
    private const val MIN_VALID_MP4_BYTES = 50_000L

    fun checkpointFile(projectDir: File): File = File(projectDir, CHECKPOINT_FILE_NAME)

    fun load(projectDir: File): ProjectPipelineCheckpoint {
        val f = checkpointFile(projectDir)
        if (!f.exists() || f.length() < 2L) return ProjectPipelineCheckpoint()
        return runCatching {
            gson.fromJson(f.readText(Charsets.UTF_8), ProjectPipelineCheckpoint::class.java)
                ?: ProjectPipelineCheckpoint()
        }.getOrDefault(ProjectPipelineCheckpoint())
    }

    fun save(projectDir: File, checkpoint: ProjectPipelineCheckpoint): ProjectPipelineCheckpoint {
        projectDir.mkdirs()
        val stamped = checkpoint.copy(updatedAtMs = System.currentTimeMillis())
        HttpClientProvider.writeBytesAtomically(
            checkpointFile(projectDir),
            gson.toJson(stamped).toByteArray(Charsets.UTF_8)
        )
        return stamped
    }

    fun update(
        projectDir: File,
        transform: (ProjectPipelineCheckpoint) -> ProjectPipelineCheckpoint
    ): ProjectPipelineCheckpoint {
        val cur = load(projectDir)
        return save(projectDir, transform(cur))
    }

    fun clear(projectDir: File) {
        runCatching { checkpointFile(projectDir).delete() }
    }

    fun buildAudioSignature(
        partIndex: Int?,
        rangeStartMs: Long,
        rangeEndMs: Long,
        wavFile: File
    ): String {
        val partTag = partIndex?.toString() ?: "full"
        val size = if (wavFile.exists()) wavFile.length() else 0L
        return "part=$partTag|$rangeStartMs|$rangeEndMs|size=$size"
    }

    fun isPartOutputVerified(record: CompletedPartRecord?, partFile: File): Boolean {
        if (!partFile.exists() || partFile.length() <= MIN_VALID_MP4_BYTES) return false
        if (record != null && record.fileSizeBytes > 0L && partFile.length() != record.fileSizeBytes) {
            return false
        }
        return true
    }

    /**
     * Validates every completed part record against disk; automatically unmarks any missing,
     * truncated, or corrupted MP4 so the pipeline cleanly re-renders only that part.
     */
    fun reconcileCompletedParts(
        projectDir: File,
        partsDir: File,
        checkpoint: ProjectPipelineCheckpoint = load(projectDir)
    ): ProjectPipelineCheckpoint {
        if (checkpoint.completedParts.isEmpty()) return checkpoint
        val verified = LinkedHashMap<Int, CompletedPartRecord>()
        var changed = false
        for ((partIdx, record) in checkpoint.completedParts) {
            val file = if (record.filePath.isNotBlank()) {
                File(record.filePath)
            } else {
                File(partsDir, "part_%02d.mp4".format(partIdx + 1))
            }
            if (isPartOutputVerified(record, file)) {
                verified[partIdx] = record
            } else {
                changed = true
            }
        }
        return if (changed) {
            save(projectDir, checkpoint.copy(completedParts = verified))
        } else {
            checkpoint
        }
    }
}
