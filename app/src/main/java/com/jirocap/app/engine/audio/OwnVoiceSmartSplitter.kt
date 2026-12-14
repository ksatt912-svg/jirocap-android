package com.jirocap.app.engine.audio

import java.io.File
import kotlin.math.abs
import kotlin.math.min

/**
 * Studio 99 Own Voice / Custom Audio Smart Split:
 * Splits a continuous user-recorded or imported narration audio file across script segments
 * at natural silence pauses without altering audio speed or pitch.
 */
object OwnVoiceSmartSplitter {

    fun findSplitSpansMs(
        samples: ShortArray,
        sampleRate: Int,
        expectedCount: Int,
        silenceThreshold: Int = 320
    ): List<Pair<Long, Long>> {
        if (expectedCount <= 0 || samples.isEmpty() || sampleRate <= 0) return emptyList()
        val totalMs = ((samples.size * 1000L) / sampleRate).coerceAtLeast(1L)
        if (expectedCount == 1) return listOf(0L to totalMs)

        val frameLen = (sampleRate / 50).coerceAtLeast(1) // 20ms
        val totalFrames = (samples.size + frameLen - 1) / frameLen
        val silent = BooleanArray(totalFrames)
        for (f in 0 until totalFrames) {
            val s = f * frameLen
            val e = min(samples.size, s + frameLen)
            var peak = 0
            for (i in s until e) {
                val a = abs(samples[i].toInt())
                if (a > peak) peak = a
            }
            silent[f] = peak < silenceThreshold
        }

        // Collect all interior silence valleys (midpointMs, durationMs)
        val valleys = mutableListOf<Pair<Long, Long>>()
        var f = 0
        while (f < totalFrames) {
            if (!silent[f]) {
                f++
                continue
            }
            var end = f
            while (end < totalFrames && silent[end]) end++
            if (f > 2 && end < totalFrames - 2) {
                val durMs = (end - f) * 20L
                val midMs = ((f + end) * 10L)
                if (durMs >= 120L) valleys += midMs to durMs
            }
            f = end
        }

        // Pick (expectedCount - 1) strongest valleys closest to evenly spaced targets
        val cutsNeeded = expectedCount - 1
        val chosenCuts = mutableListOf<Long>()
        if (valleys.size >= cutsNeeded) {
            val ranked = valleys.sortedByDescending { it.second }.take(cutsNeeded).map { it.first }.sorted()
            chosenCuts.addAll(ranked)
        } else {
            // Mix found valleys with proportional cuts to reach exact count
            chosenCuts.addAll(valleys.map { it.first })
            for (k in 1..cutsNeeded) {
                if (chosenCuts.size >= cutsNeeded) break
                val ideal = (totalMs * k) / expectedCount
                if (chosenCuts.none { abs(it - ideal) < 350L }) {
                    chosenCuts.add(ideal)
                }
            }
            while (chosenCuts.size < cutsNeeded) {
                chosenCuts.add((totalMs * (chosenCuts.size + 1)) / expectedCount)
            }
            chosenCuts.sort()
        }

        val spans = mutableListOf<Pair<Long, Long>>()
        var prev = 0L
        val orderedCuts = chosenCuts.take(cutsNeeded)
        for (i in orderedCuts.indices) {
            val remainingCutsAfter = cutsNeeded - 1 - i
            val minStep = min(100L, (totalMs / expectedCount.coerceAtLeast(1)).coerceAtLeast(1L))
            val maxCut = (totalMs - (remainingCutsAfter + 1L) * minStep).coerceAtLeast(prev)
            val minCut = (prev + minStep).coerceAtMost(maxCut)
            val c = orderedCuts[i].coerceIn(minCut, maxCut)
            spans += prev to c
            prev = c
        }
        spans += prev to totalMs
        return spans
    }

    /**
     * Character-weighted pause-snapped splitter for Universal Flow TTS (Nara, VoxCPM2, Gemini).
     * Anchors each sentence boundary by proportional Burmese text length and snaps to the quietest
     * acoustic energy valley within a local window so cuts land cleanly on natural breath pauses.
     */
    fun findWeightedSplitSpansMs(
        samples: ShortArray,
        sampleRate: Int,
        lineWeights: List<Int>
    ): List<Pair<Long, Long>> {
        val count = lineWeights.size
        if (count <= 0 || samples.isEmpty() || sampleRate <= 0) return emptyList()
        val totalMs = ((samples.size * 1000L) / sampleRate).coerceAtLeast(1L)
        if (count == 1) return listOf(0L to totalMs)

        val frameLen = (sampleRate / 50).coerceAtLeast(1) // 20ms frames
        val totalFrames = (samples.size + frameLen - 1) / frameLen
        val frameEnergy = DoubleArray(totalFrames)
        for (f in 0 until totalFrames) {
            val s = f * frameLen
            val e = min(samples.size, s + frameLen)
            var sumSq = 0.0
            for (i in s until e) {
                val v = samples[i].toDouble()
                sumSq += v * v
            }
            frameEnergy[f] = sumSq / (e - s).coerceAtLeast(1)
        }

        val safeWeights = lineWeights.map { it.coerceAtLeast(1).toDouble() }
        val totalWeight = safeWeights.sum().coerceAtLeast(1.0)
        val spans = mutableListOf<Pair<Long, Long>>()
        var prevMs = 0L
        var cumWeight = 0.0

        for (i in 0 until count - 1) {
            cumWeight += safeWeights[i]
            val idealMs = ((totalMs * cumWeight) / totalWeight).toLong()
            val segShareMs = ((totalMs * safeWeights[i]) / totalWeight).toLong().coerceAtLeast(250L)
            val windowMs = (segShareMs * 0.28).toLong().coerceIn(140L, 1200L)
            val remainingLines = count - 1 - i
            val minStep = min(120L, (totalMs / count).coerceAtLeast(1L))
            val minCutMs = (prevMs + minStep).coerceAtMost(totalMs - remainingLines * minStep)
            val maxCutMs = (totalMs - remainingLines * minStep).coerceAtLeast(minCutMs)

            val searchStartMs = (idealMs - windowMs).coerceIn(minCutMs, maxCutMs)
            val searchEndMs = (idealMs + windowMs).coerceIn(searchStartMs, maxCutMs)
            val fStart = (searchStartMs / 20L).toInt().coerceIn(0, (totalFrames - 1).coerceAtLeast(0))
            val fEnd = (searchEndMs / 20L).toInt().coerceIn(fStart, (totalFrames - 1).coerceAtLeast(0))

            var bestFrame = ((idealMs / 20L).toInt()).coerceIn(fStart, fEnd)
            var bestScore = Double.MAX_VALUE
            for (f in fStart..fEnd) {
                val distPenalty = 1.0 + (abs(f * 20L - idealMs).toDouble() / windowMs.coerceAtLeast(1L)) * 0.35
                val score = (frameEnergy[f] + 100.0) * distPenalty
                if (score < bestScore) {
                    bestScore = score
                    bestFrame = f
                }
            }
            val cutMs = (bestFrame * 20L).coerceIn(minCutMs, maxCutMs)
            spans += prevMs to cutMs
            prevMs = cutMs
        }
        spans += prevMs to totalMs
        return spans
    }

    fun splitWavFileIntoSegments(
        sourceWav: File,
        outDir: File,
        expectedCount: Int
    ): List<Pair<File, Long>> {
        val wav = AudioPcmDsp.readWavMono(sourceWav)
        val spans = findSplitSpansMs(wav.samples, wav.sampleRate, expectedCount)
        outDir.mkdirs()
        return spans.mapIndexed { idx, (startMs, endMs) ->
            val s = ((startMs * wav.sampleRate) / 1000L).toInt().coerceIn(0, wav.samples.size)
            val e = ((endMs * wav.sampleRate) / 1000L).toInt().coerceIn(s, wav.samples.size)
            val slice = wav.samples.copyOfRange(s, e)
            val f = File(outDir, "own_voice_$idx.wav")
            AudioPcmDsp.writeWavMono(slice, wav.sampleRate, f)
            f to (endMs - startMs).coerceAtLeast(100L)
        }
    }
}
