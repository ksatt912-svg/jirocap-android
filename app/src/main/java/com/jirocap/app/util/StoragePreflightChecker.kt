package com.jirocap.app.util

import android.os.StatFs
import java.io.File
import java.util.Locale

data class StoragePreflightResult(
    val ok: Boolean,
    val availableBytes: Long,
    val requiredBytes: Long,
    val operationLabel: String
)

class InsufficientStorageException(
    val availableBytes: Long,
    val requiredBytes: Long,
    message: String
) : IllegalStateException(message)

/**
 * StatFs-based pre-flight storage checker preventing mid-render / mid-merge ENOSPC crashes
 * on long 60-90+ minute videos.
 */
object StoragePreflightChecker {
    private const val MB = 1024L * 1024L
    internal const val SAFETY_MARGIN_BYTES = 150L * MB

    fun queryAvailableBytes(dir: File): Long {
        val existing = findExistingParent(dir) ?: return 0L
        return runCatching { StatFs(existing.absolutePath).availableBytes }.getOrDefault(0L)
    }

    private fun findExistingParent(file: File): File? {
        var cur: File? = file
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur
    }

    fun estimatePartRenderRequiredBytes(
        partDurationMs: Long,
        estimatedVideoBytesPerSec: Long = 800_000L // ~6.4 Mbps ceiling for 720p/1080p + temp WAVs
    ): Long {
        val secs = (partDurationMs.coerceAtLeast(10_000L) / 1000L)
        // orig_audio.wav (48KB/s) + master_audio.wav (48KB/s) + raw_master (48KB/s) + chunk/output MP4
        val audioWorkBytes = secs * 150_000L
        val videoOutBytes = secs * estimatedVideoBytesPerSec
        return audioWorkBytes + videoOutBytes + SAFETY_MARGIN_BYTES
    }

    fun estimateAuto10MinRunRequiredBytes(
        sourceDurationMs: Long,
        sourceFileBytes: Long
    ): Long {
        val partWork = estimatePartRenderRequiredBytes(600_000L)
        // Final merged MP4 + all part MP4s (~1.4x source or ~35MB/min capped reasonably)
        val durationMin = (sourceDurationMs.coerceAtLeast(60_000L) / 60_000L)
        val estimatedTotalOutput = maxOf(
            (sourceFileBytes * 1.15).toLong(),
            durationMin * 25L * MB
        )
        return partWork + estimatedTotalOutput + SAFETY_MARGIN_BYTES
    }

    fun estimateMergeRequiredBytes(chunkFiles: List<File>): Long {
        val totalChunksBytes = chunkFiles.sumOf { it.length().coerceAtLeast(0L) }
        return (totalChunksBytes * 1.15).toLong() + SAFETY_MARGIN_BYTES
    }

    fun checkSpace(
        dir: File,
        requiredBytes: Long,
        operationLabel: String,
        availableBytesProvider: (File) -> Long = ::queryAvailableBytes
    ): StoragePreflightResult {
        val avail = availableBytesProvider(dir).coerceAtLeast(0L)
        val req = requiredBytes.coerceAtLeast(0L)
        return StoragePreflightResult(
            ok = avail >= req,
            availableBytes = avail,
            requiredBytes = req,
            operationLabel = operationLabel
        )
    }

    fun requireSpace(
        dir: File,
        requiredBytes: Long,
        operationLabel: String,
        availableBytesProvider: (File) -> Long = ::queryAvailableBytes
    ) {
        val res = checkSpace(dir, requiredBytes, operationLabel, availableBytesProvider)
        if (!res.ok) {
            val availStr = formatBytes(res.availableBytes)
            val reqStr = formatBytes(res.requiredBytes)
            val msg = "ဖုန်း Storage မလောက်ပါ ($operationLabel): လက်ရှိ $availStr သာကျန်ပြီး အနည်းဆုံး $reqStr လိုအပ်ပါသည်။ " +
                "Insufficient storage ($availStr free, need ~$reqStr)."
            DiagnosticsLogger.error("Storage", msg)
            throw InsufficientStorageException(res.availableBytes, res.requiredBytes, msg)
        }
    }

    fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB", gb)
        } else {
            String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
