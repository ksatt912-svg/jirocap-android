package com.jirocap.app.engine.video

import com.jirocap.app.data.local.FairUseConfig
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.engine.audio.PlacedAudioCue
import kotlin.math.min
import kotlin.math.roundToLong

enum class PlannedClipKind { MOVE, FREEZE_ZOOM }

data class PlannedVideoClip(
    val kind: PlannedClipKind,
    val srcStartMs: Long,
    val srcEndMs: Long,
    val outStartMs: Long,
    val outEndMs: Long,
    val videoSpeed: Float,
    val freezeZoomStart: Float = 1.0f,
    val freezeZoomEnd: Float = 1.0f
)

data class FairUsePlan(
    val clips: List<PlannedVideoClip>,
    val audioCues: List<PlacedAudioCue>,
    val subtitleCues: List<TimedSubtitleCue>,
    val totalOutputDurationMs: Long,
    val keptSourceMs: Long,
    val totalSourceMs: Long,
    val freezeCount: Int
) {
    val actualKeepPercent: Float
        get() = if (totalSourceMs <= 0L) 100f else ((keptSourceMs * 100f) / totalSourceMs.toFloat()).coerceIn(0f, 100f)
}

/**
 * Deterministic timeline planner implementing Studio 99 sync rules:
 * - Dubbing: 1:1 locked source timeline (no scene cutting; TTS handles <=1.25x duration-fit).
 * - Recap Translate / Original Recap (Fair Use OFF): Local Recap Smart Sync (max speed-up 1.25x;
 *   Auto Freeze OFF -> smooth slow-mo; Auto Freeze ON -> 1.35x slow cap + freeze-zoom on still spots).
 * - Fair Use ON: 1.5s source pieces (default 55% keep), skipping intermediate pieces, with
 *   exact slow-motion (0.5x = 3.0s) when Auto Freeze OFF or 1.35x slow + freezedetect zoom when ON.
 */
object FairUseTimelinePlanner {

    fun buildPlan(
        mode: WorkflowMode,
        segments: List<SegmentEntity>,
        fairUse: FairUseConfig,
        freezeSpotsMs: List<Long>,
        sourceDurationMs: Long
    ): FairUsePlan {
        val safeSrcTotal = sourceDurationMs.coerceAtLeast(1_000L)
        val activeSegs = segments.filter { !it.isSkipped && it.burmeseText.isNotBlank() }

        // Mode 2: Dubbing strictly locks 1:1 source timeline
        if (mode == WorkflowMode.DUBBING || activeSegs.isEmpty()) {
            val clip = PlannedVideoClip(
                kind = PlannedClipKind.MOVE,
                srcStartMs = 0L,
                srcEndMs = safeSrcTotal,
                outStartMs = 0L,
                outEndMs = safeSrcTotal,
                videoSpeed = 1.0f
            )
            val audio = activeSegs.mapNotNull { seg ->
                val path = seg.ttsAudioPath ?: return@mapNotNull null
                PlacedAudioCue(seg.id, seg.startMs, seg.endMs.coerceAtLeast(seg.startMs + 250L), path)
            }
            val subs = activeSegs.map { seg ->
                TimedSubtitleCue(seg.startMs * 1_000L, seg.endMs.coerceAtLeast(seg.startMs + 250L) * 1_000L, seg.burmeseText)
            }
            return FairUsePlan(listOf(clip), audio, subs, safeSrcTotal, safeSrcTotal, safeSrcTotal, 0)
        }

        val clips = mutableListOf<PlannedVideoClip>()
        val audioCues = mutableListOf<PlacedAudioCue>()
        val subCues = mutableListOf<TimedSubtitleCue>()
        var outCursorMs = 0L
        var keptSrcMs = 0L
        var freezeCount = 0

        for (seg in activeSegs) {
            val segSrcStart = seg.startMs.coerceIn(0L, safeSrcTotal - 200L)
            val segSrcEnd = seg.endMs.coerceIn(segSrcStart + 200L, safeSrcTotal)
            val segSrcDur = (segSrcEnd - segSrcStart).coerceAtLeast(200L)
            val targetOutDur = (if (seg.ttsDurationMs > 0L) seg.ttsDurationMs else segSrcDur).coerceAtLeast(400L)
            val segOutStart = outCursorMs

            if (fairUse.enabled) {
                val pieceMs = fairUse.pieceDurationMs.coerceIn(1_000L, 3_000L)
                val keepFrac = (fairUse.keepPercent.coerceIn(25, 100) / 100f)
                val strideMs = (pieceMs / keepFrac).roundToLong().coerceAtLeast(pieceMs)
                var srcPos = segSrcStart
                var remOut = targetOutDur

                while (remOut > 120L && srcPos < segSrcEnd) {
                    val liveSrc = min(pieceMs, segSrcEnd - srcPos).coerceAtLeast(150L)
                    if (fairUse.autoFreezeEnabled) {
                        // Cap slow-mo at 1.35x -> output of live piece is up to liveSrc * 1.35, pad remainder with FREEZE_ZOOM
                        val moveOut = min(remOut, (liveSrc * fairUse.freezeMaxSlowMo).roundToLong()).coerceAtLeast(150L)
                        val speed = (liveSrc.toFloat() / moveOut.toFloat()).coerceIn(1f / fairUse.freezeMaxSlowMo, fairUse.localRecapMaxSpeed)
                        clips += PlannedVideoClip(
                            kind = PlannedClipKind.MOVE,
                            srcStartMs = srcPos,
                            srcEndMs = srcPos + liveSrc,
                            outStartMs = outCursorMs,
                            outEndMs = outCursorMs + moveOut,
                            videoSpeed = speed
                        )
                        outCursorMs += moveOut
                        keptSrcMs += liveSrc
                        remOut -= moveOut

                        if (remOut > 250L) {
                            val freezeOut = min(remOut, 1500L)
                            val stillT = pickNearestStillSpot(freezeSpotsMs, srcPos, srcPos + liveSrc)
                            clips += PlannedVideoClip(
                                kind = PlannedClipKind.FREEZE_ZOOM,
                                srcStartMs = stillT,
                                srcEndMs = (stillT + 160L).coerceAtMost(safeSrcTotal),
                                outStartMs = outCursorMs,
                                outEndMs = outCursorMs + freezeOut,
                                videoSpeed = 1.0f,
                                freezeZoomStart = 1.00f,
                                freezeZoomEnd = 1.06f
                            )
                            outCursorMs += freezeOut
                            freezeCount++
                            remOut -= freezeOut
                        }
                    } else {
                        // Studio 99 default: 1.5s pieces played at ~0.5x (3.0s) skipping intermediate pieces
                        val pieceOut = min(remOut, (liveSrc * 2L)).coerceAtLeast(150L)
                        val speed = (liveSrc.toFloat() / pieceOut.toFloat()).coerceIn(0.45f, fairUse.localRecapMaxSpeed)
                        clips += PlannedVideoClip(
                            kind = PlannedClipKind.MOVE,
                            srcStartMs = srcPos,
                            srcEndMs = srcPos + liveSrc,
                            outStartMs = outCursorMs,
                            outEndMs = outCursorMs + pieceOut,
                            videoSpeed = speed
                        )
                        outCursorMs += pieceOut
                        keptSrcMs += liveSrc
                        remOut -= pieceOut
                    }
                    srcPos += strideMs
                }

                // If audio is still longer than available source pieces in segment, extend safely
                if (remOut > 120L) {
                    val tailT = pickNearestStillSpot(freezeSpotsMs, segSrcStart, segSrcEnd)
                    if (fairUse.autoFreezeEnabled) {
                        clips += PlannedVideoClip(
                            kind = PlannedClipKind.FREEZE_ZOOM,
                            srcStartMs = tailT,
                            srcEndMs = (tailT + 160L).coerceAtMost(safeSrcTotal),
                            outStartMs = outCursorMs,
                            outEndMs = outCursorMs + remOut,
                            videoSpeed = 1.0f,
                            freezeZoomStart = 1.00f,
                            freezeZoomEnd = 1.06f
                        )
                        freezeCount++
                    } else {
                        val safeTailEnd = (segSrcEnd).coerceAtLeast(segSrcStart + 200L)
                        val safeTailStart = (safeTailEnd - min(pieceMs, segSrcDur)).coerceAtLeast(segSrcStart)
                        val srcSpan = (safeTailEnd - safeTailStart).coerceAtLeast(150L)
                        clips += PlannedVideoClip(
                            kind = PlannedClipKind.MOVE,
                            srcStartMs = safeTailStart,
                            srcEndMs = safeTailEnd,
                            outStartMs = outCursorMs,
                            outEndMs = outCursorMs + remOut,
                            videoSpeed = (srcSpan.toFloat() / remOut.toFloat()).coerceIn(0.45f, fairUse.localRecapMaxSpeed)
                        )
                        keptSrcMs += srcSpan
                    }
                    outCursorMs += remOut
                }
            } else {
                // Fair Use OFF: Local RECAP Smart Sync (cap speed-up <= 1.25x)
                val rawSpeed = segSrcDur.toFloat() / targetOutDur.toFloat()
                if (fairUse.autoFreezeEnabled && rawSpeed < (1f / fairUse.freezeMaxSlowMo)) {
                    val moveOut = (segSrcDur * fairUse.freezeMaxSlowMo).roundToLong().coerceAtMost(targetOutDur)
                    val freezeOut = (targetOutDur - moveOut).coerceAtLeast(0L)
                    clips += PlannedVideoClip(
                        kind = PlannedClipKind.MOVE,
                        srcStartMs = segSrcStart,
                        srcEndMs = segSrcEnd,
                        outStartMs = outCursorMs,
                        outEndMs = outCursorMs + moveOut,
                        videoSpeed = (segSrcDur.toFloat() / moveOut.coerceAtLeast(1L)).coerceIn(0.5f, fairUse.localRecapMaxSpeed)
                    )
                    outCursorMs += moveOut
                    keptSrcMs += segSrcDur
                    if (freezeOut > 120L) {
                        val stillT = pickNearestStillSpot(freezeSpotsMs, segSrcStart, segSrcEnd)
                        clips += PlannedVideoClip(
                            kind = PlannedClipKind.FREEZE_ZOOM,
                            srcStartMs = stillT,
                            srcEndMs = (stillT + 160L).coerceAtMost(safeSrcTotal),
                            outStartMs = outCursorMs,
                            outEndMs = outCursorMs + freezeOut,
                            videoSpeed = 1.0f,
                            freezeZoomStart = 1.00f,
                            freezeZoomEnd = 1.06f
                        )
                        outCursorMs += freezeOut
                        freezeCount++
                    }
                } else {
                    val clampedSpeed = rawSpeed.coerceIn(0.50f, fairUse.localRecapMaxSpeed)
                    val actualOut = if (rawSpeed > fairUse.localRecapMaxSpeed) {
                        // Trim excess source smoothly at <= 1.25x to keep frame-locked audio sync
                        targetOutDur
                    } else {
                        targetOutDur
                    }
                    val usedSrc = min(segSrcDur, (actualOut * clampedSpeed).roundToLong()).coerceAtLeast(150L)
                    clips += PlannedVideoClip(
                        kind = PlannedClipKind.MOVE,
                        srcStartMs = segSrcStart,
                        srcEndMs = segSrcStart + usedSrc,
                        outStartMs = outCursorMs,
                        outEndMs = outCursorMs + actualOut,
                        videoSpeed = clampedSpeed
                    )
                    outCursorMs += actualOut
                    keptSrcMs += usedSrc
                }
            }

            val segOutEnd = outCursorMs
            seg.ttsAudioPath?.let { path ->
                audioCues += PlacedAudioCue(seg.id, segOutStart, segOutEnd, path)
            }
            subCues += TimedSubtitleCue(segOutStart * 1_000L, segOutEnd * 1_000L, seg.burmeseText)
        }

        return FairUsePlan(
            clips = clips,
            audioCues = audioCues,
            subtitleCues = subCues,
            totalOutputDurationMs = outCursorMs.coerceAtLeast(500L),
            keptSourceMs = keptSrcMs,
            totalSourceMs = safeSrcTotal,
            freezeCount = freezeCount
        )
    }

    private fun pickNearestStillSpot(spots: List<Long>, startMs: Long, endMs: Long): Long {
        val inside = spots.firstOrNull { it in startMs..endMs }
        return inside ?: ((startMs + endMs) / 2L)
    }
}
