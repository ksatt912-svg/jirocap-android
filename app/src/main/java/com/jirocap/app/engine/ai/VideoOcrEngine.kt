package com.jirocap.app.engine.ai

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

enum class OcrScriptLanguage { LATIN, CHINESE, JAPANESE, KOREAN }

object VideoOcrEngine {

    internal fun normalizeOcrScanRange(
        durationMs: Long,
        startMs: Long = 0L,
        endMs: Long = durationMs
    ): Pair<Long, Long> {
        val safeDur = durationMs.coerceAtLeast(0L)
        val safeStart = startMs.coerceIn(0L, safeDur)
        val safeEnd = endMs.coerceIn(safeStart, safeDur)
        return safeStart to safeEnd
    }

    suspend fun extractHardcodedSubtitles(
        videoPath: String,
        projectId: String,
        durationMs: Long,
        language: OcrScriptLanguage = OcrScriptLanguage.CHINESE,
        sampleStepMs: Long = 1000L,
        cropBottomFraction: Float = 0.32f,
        startMs: Long = 0L,
        endMs: Long = durationMs,
        onProgress: (Int) -> Unit = {}
    ): List<SegmentEntity> = withContext(Dispatchers.IO) {
        val (safeStartMs, safeEndMs) = normalizeOcrScanRange(durationMs, startMs, endMs)
        if (safeEndMs <= safeStartMs) return@withContext emptyList()
        val spanMs = (safeEndMs - safeStartMs).coerceAtLeast(1L)

        val recognizer = when (language) {
            OcrScriptLanguage.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            OcrScriptLanguage.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            OcrScriptLanguage.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            OcrScriptLanguage.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        }
        val retriever = MediaMetadataRetriever()
        val out = mutableListOf<SegmentEntity>()
        try {
            retriever.setDataSource(videoPath)
            var currentText = ""
            var currentStartMs = safeStartMs
            var tMs = safeStartMs
            val stepMs = sampleStepMs.coerceAtLeast(400L)
            while (tMs < safeEndMs) {
                currentCoroutineContext().ensureActive()
                TaskPauseController.awaitIfPaused()

                val frameText = try {
                    var bmp: Bitmap? = null
                    var subBmp: Bitmap? = null
                    try {
                        bmp = retriever.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        if (bmp != null) {
                            val cropY = (bmp.height * (1f - cropBottomFraction)).toInt().coerceIn(0, (bmp.height - 2).coerceAtLeast(0))
                            val cropH = (bmp.height - cropY).coerceAtLeast(2).coerceAtMost(bmp.height - cropY)
                            subBmp = Bitmap.createBitmap(bmp, 0, cropY, bmp.width, cropH)
                            bmp.recycle()
                            bmp = null
                            val result = recognizer.process(InputImage.fromBitmap(subBmp, 0)).await()
                            result.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                        } else null
                    } finally {
                        runCatching { subBmp?.recycle() }
                        runCatching { bmp?.recycle() }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    DiagnosticsLogger.warn("VideoOCR", "Frame OCR skipped at ${tMs}ms: ${err.message}")
                    null
                }

                if (frameText != null && frameText != currentText) {
                    if (currentText.isNotBlank() && tMs > currentStartMs) {
                        out += SegmentEntity(
                            projectId = projectId,
                            orderIndex = out.size,
                            beatId = "O${out.size + 1}",
                            startMs = currentStartMs,
                            endMs = tMs,
                            originalText = currentText,
                            status = SegmentStatus.TRANSCRIBED.name
                        )
                    }
                    currentText = frameText
                    currentStartMs = tMs
                }

                tMs += stepMs
                onProgress((((tMs - safeStartMs) * 100L) / spanMs).toInt().coerceIn(0, 100))
            }
            if (currentText.isNotBlank()) {
                out += SegmentEntity(
                    projectId = projectId,
                    orderIndex = out.size,
                    beatId = "O${out.size + 1}",
                    startMs = currentStartMs,
                    endMs = safeEndMs.coerceAtLeast(currentStartMs + 500L),
                    originalText = currentText,
                    status = SegmentStatus.TRANSCRIBED.name
                )
            }
        } finally {
            runCatching { recognizer.close() }
            runCatching { retriever.release() }
        }
        out
    }
}
