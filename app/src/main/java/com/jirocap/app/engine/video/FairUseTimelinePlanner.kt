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
 * - Dubbing: 1:1 locked source timeline (no scene cutting; TTS handles <=1.25x duration-fit),
 *   strictly scoped to [partRangeMs] when rendering a 10-minute part so Part 1..N never re-render the full movie.
 * - Recap Translate / Original Recap (Fair Use OFF): Local Recap Smart Sync (max speed-up 1.25x;
 *   Auto Freeze OFF -> smooth slow-mo; Auto Freeze ON -> 1.35x slow cap + freeze-zoom on still spots).
 * - Fair Use ON: 1.5s source pieces (default 55% keep), skipping intermediate pieces, with
 *   exact slow-motion (0.5x = 3.0s) when Auto Freeze OFF or 1.35x slow + freezedetect zoom when ON.
 *
 * Sync Invariant: Every MOVE clip guarantees `srcEndMs <= segSrcEnd` and
 * `round((srcEndMs - srcStartMs) / videoSpeed) == (outEndMs - outStartMs)`, and every segment's
 * emitted video duration matches its target narration duration with zero dropped remainder.
 */
object FairUseTimelinePlanner {

    fun buildPlan(
        mode: WorkflowMode,
        segments: List<SegmentEntity>,
        fairUse: FairUseConfig,
        freezeSpotsMs: List<Long>,
        sourceDurationMs: Long,
        partRangeMs: Pair<Long, Long>? = null
    ): FairUsePlan {
        val safeSrcTotal = sourceDurationMs.coerceAtLeast(1_000L)
        val activeSegs = segments.filter { !it.isSkipped && it.burmeseText.isNotBlank() }

        // Mode 2: Dubbing strictly locks 1:1 source timeline (bounded to partRangeMs when rendering a part)
        if (mode == WorkflowMode.DUBBING || activeSegs.isEmpty()) {
            val partStart = partRangeMs?.first?.coerceIn(0L, (safeSrcTotal - 200L).coerceAtLeast(0L)) ?: 0L
            val partEnd = partRangeMs?.second?.coerceIn(partStart + 200L, safeSrcTotal) ?: safeSrcTotal
            val partDur = (partEnd - partStart).coerceAtLeast(200L)

            val clip = PlannedVideoClip(
                kind = PlannedClipKind.MOVE,
                srcStartMs = partStart,
                srcEndMs = partEnd,
                outStartMs = 0L,
                outEndMs = partDur,
                videoSpeed = 1.0f
            )
            val scopedSegs = if (partRangeMs != null) {
                activeSegs.filter { it.endMs > partStart && it.startMs < partEnd }
            } else {
                activeSegs
            }
            val audio = scopedSegs.mapNotNull { seg ->
                val path = seg.ttsAudioPath ?: return@mapNotNull null
                val relStart = (seg.startMs - partStart).coerceIn(0L, (partDur - 100L).coerceAtLeast(0L))
                val relEnd = (seg.endMs - partStart).coerceIn(relStart + 250L, partDur.coerceAtLeast(relStart + 250L))
                PlacedAudioCue(seg.id, relStart, relEnd, path)
            }
            val subs = scopedSegs.map { seg ->
                val relStart = (seg.startMs - partStart).coerceIn(0L, (partDur - 100L).coerceAtLeast(0L))
                val relEnd = (seg.endMs - partStart).coerceIn(relStart + 250L, partDur.coerceAtLeast(relStart + 250L))
                TimedSubtitleCue(relStart * 1_000L, relEnd * 1_000L, seg.burmeseText)
            }
            return FairUsePlan(listOf(clip), audio, subs, partDur, partDur, partDur, 0)
        }

        val clips = mutableListOf<PlannedVideoClip>()
        val audioCues = mutableListOf<PlacedAudioCue>()
        val subCues = mutableListOf<TimedSubtitleCue>()
        var outCursorMs = 0L
        var keptSrcMs = 0L
        var freezeCount = 0

        val maxSpeed = fairUse.localRecapMaxSpeed.coerceIn(1.0f, 1.5f)
        val freezeMinSpeed = (1f / fairUse.freezeMaxSlowMo.coerceIn(1.05f, 2.0f))

        fun emitSyncedMove(
            srcStart: Long,
            srcMaxEnd: Long,
            desiredOutMs: Long,
            minSpeed: Float
        ): Long {
            val availSrc = (srcMaxEnd - srcStart).coerceAtLeast(1L)
            val maxPossibleOut = (availSrc.toDouble() / minSpeed.toDouble()).roundToLong().coerceAtLeast(1L)
            val actualOut = min(desiredOutMs, maxPossibleOut).coerceAtLeast(1L)
            val rawSpeed = availSrc.toFloat() / actualOut.toFloat()
            val usedSrc = if (rawSpeed > maxSpeed) {
                (actualOut.toDouble() * maxSpeed.toDouble()).roundToLong().coerceIn(1L, availSrc)
            } else {
                availSrc
            }
            val exactSpeed = (usedSrc.toFloat() / actualOut.toFloat()).coerceIn(minSpeed * 0.99f, maxSpeed * 1.01f)
            clips += PlannedVideoClip(
                kind = PlannedClipKind.MOVE,
                srcStartMs = srcStart,
                srcEndMs = srcStart + usedSrc,
                outStartMs = outCursorMs,
                outEndMs = outCursorMs + actualOut,
                videoSpeed = exactSpeed
            )
            outCursorMs += actualOut
            keptSrcMs += usedSrc
            return actualOut
        }

        fun emitFreezeZoom(stillTimeMs: Long, durationMs: Long) {
            if (durationMs <= 0L) return
            val clampedStill = stillTimeMs.coerceIn(0L, (safeSrcTotal - 160L).coerceAtLeast(0L))
            clips += PlannedVideoClip(
                kind = PlannedClipKind.FREEZE_ZOOM,
                srcStartMs = clampedStill,
                srcEndMs = (clampedStill + 160L).coerceAtMost(safeSrcTotal),
                outStartMs = outCursorMs,
                outEndMs = outCursorMs + durationMs,
                videoSpeed = 1.0f,
                freezeZoomStart = 1.00f,
                freezeZoomEnd = 1.06f
            )
            outCursorMs += durationMs
            freezeCount++
        }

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
                val minSpeed = if (fairUse.autoFreezeEnabled) freezeMinSpeed else 0.50f
                var srcPos = segSrcStart
                var remOut = targetOutDur

                while (remOut > 0L && srcPos < segSrcEnd) {
                    val availSrc = segSrcEnd - srcPos
                    if (availSrc < 120L) break
                    val liveSrc = min(pieceMs, availSrc)
                    val moveOut = emitSyncedMove(
                        srcStart = srcPos,
                        srcMaxEnd = srcPos + liveSrc,
                        desiredOutMs = remOut,
                        minSpeed = minSpeed
                    )
                    remOut -= moveOut

                    if (fairUse.autoFreezeEnabled && remOut > 250L) {
                        val freezeOut = min(remOut, 1500L)
                        val stillT = pickNearestStillSpot(freezeSpotsMs, srcPos, srcPos + liveSrc)
                        emitFreezeZoom(stillT, freezeOut)
                        remOut -= freezeOut
                    }
                    srcPos += strideMs
                }

                // Cover any remaining narration duration with exact A/V sync (zero dropped remainder)
                if (remOut > 0L) {
                    val tailT = pickNearestStillSpot(freezeSpotsMs, segSrcStart, segSrcEnd)
                    if (fairUse.autoFreezeEnabled) {
                        emitFreezeZoom(tailT, remOut)
                    } else {
                        val safeTailStart = (segSrcEnd - min(pieceMs, segSrcDur)).coerceAtLeast(segSrcStart)
                        var guard = 0
                        while (remOut > 0L && guard++ < 40) {
                            val chunkOut = emitSyncedMove(
                                srcStart = safeTailStart,
                                srcMaxEnd = segSrcEnd,
                                desiredOutMs = remOut,
                                minSpeed = minSpeed
                            )
                            remOut -= chunkOut
                        }
                        if (remOut > 0L) {
                            emitFreezeZoom(tailT, remOut)
                        }
                    }
                }
            } else {
                // Fair Use OFF: Local RECAP Smart Sync (cap speed-up <= 1.25x)
                val minSpeed = if (fairUse.autoFreezeEnabled) freezeMinSpeed else 0.50f
                var remOut = targetOutDur
                val firstOut = emitSyncedMove(
                    srcStart = segSrcStart,
                    srcMaxEnd = segSrcEnd,
                    desiredOutMs = remOut,
                    minSpeed = minSpeed
                )
                remOut -= firstOut

                if (remOut > 0L) {
                    val stillT = pickNearestStillSpot(freezeSpotsMs, segSrcStart, segSrcEnd)
                    if (fairUse.autoFreezeEnabled) {
                        emitFreezeZoom(stillT, remOut)
                    } else {
                        var guard = 0
                        while (remOut > 0L && guard++ < 40) {
                            val chunkOut = emitSyncedMove(
                                srcStart = segSrcStart,
                                srcMaxEnd = segSrcEnd,
                                desiredOutMs = remOut,
                                minSpeed = minSpeed
                            )
                            remOut -= chunkOut
                        }
                        if (remOut > 0L) {
                            emitFreezeZoom(stillT, remOut)
                        }
                    }
                }
            }

            val segOutEnd = outCursorMs
            seg.ttsAudioPath?.let { path ->
                audioCues += PlacedAudioCue(seg.id, segOutStart, segOutEnd, path)
            }
            subCues += TimedSubtitleCue(segOutStart * 1_000L, segOutEnd * 1_000L, seg.burmeseText)
        }

        val effectiveSourceSpan = partRangeMs?.let { (s, e) -> (e - s).coerceAtLeast(1_000L) } ?: safeSrcTotal
        return FairUsePlan(
            clips = clips,
            audioCues = audioCues,
            subtitleCues = subCues,
            totalOutputDurationMs = outCursorMs.coerceAtLeast(500L),
            keptSourceMs = keptSrcMs,
            totalSourceMs = effectiveSourceSpan,
            freezeCount = freezeCount
        )
    }

    private fun pickNearestStillSpot(spots: List<Long>, startMs: Long, endMs: Long): Long {
        val inside = spots.firstOrNull { it in startMs..endMs }
        return inside ?: ((startMs + endMs) / 2L)
    }
}
