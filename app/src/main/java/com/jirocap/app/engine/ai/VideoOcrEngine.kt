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
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

enum class OcrScriptLanguage { LATIN, CHINESE, JAPANESE, KOREAN }

object VideoOcrEngine {
    suspend fun extractHardcodedSubtitles(
        videoPath: String,
        projectId: String,
        durationMs: Long,
        language: OcrScriptLanguage = OcrScriptLanguage.CHINESE,
        sampleStepMs: Long = 1000L,
        cropBottomFraction: Float = 0.32f,
        onProgress: (Int) -> Unit = {}
    ): List<SegmentEntity> = withContext(Dispatchers.IO) {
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
            var currentStartMs = 0L
            var tMs = 0L
            while (tMs < durationMs) {
                TaskPauseController.awaitIfPaused()
                val bmp = retriever.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (bmp != null) {
                    val cropY = (bmp.height * (1f - cropBottomFraction)).toInt().coerceIn(0, bmp.height - 2)
                    val cropH = (bmp.height - cropY).coerceAtLeast(2)
                    val subBmp = Bitmap.createBitmap(bmp, 0, cropY, bmp.width, cropH)
                    bmp.recycle()
                    val result = recognizer.process(InputImage.fromBitmap(subBmp, 0)).await()
                    subBmp.recycle()
                    val text = result.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                    if (text != currentText) {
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
                        currentText = text
                        currentStartMs = tMs
                    }
                }
                tMs += sampleStepMs.coerceAtLeast(400L)
                onProgress(((tMs * 100L) / durationMs.coerceAtLeast(1L)).toInt().coerceIn(0, 100))
            }
            if (currentText.isNotBlank()) {
                out += SegmentEntity(
                    projectId = projectId,
                    orderIndex = out.size,
                    beatId = "O${out.size + 1}",
                    startMs = currentStartMs,
                    endMs = durationMs.coerceAtLeast(currentStartMs + 500L),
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
