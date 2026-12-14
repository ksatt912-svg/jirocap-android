package com.jirocap.app.engine.video

import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Aspect-aware Burmese/Unicode subtitle cue splitter.
 * Breaks long TTS narration segments into clean <= 2-line sub-cues synchronized proportionally
 * with the segment's exact TTS audio timeline, adapting automatically to 16:9, 9:16, 1:1, and 4:5.
 */
object SubtitleCueSplitter {

    private data class VisualToken(
        val text: String,
        val visualUnits: Int,
        val endsSentence: Boolean,
        val endsClause: Boolean,
        val followedBySpace: Boolean
    )

    /**
     * Expands a list of segment-level cues into balanced <= 2-line timed sub-cues for the
     * given output video frame dimensions and configured subtitle font size.
     */
    fun splitAllCues(
        cues: List<TimedSubtitleCue>,
        frameW: Int,
        frameH: Int,
        fontSizeSp: Float
    ): List<TimedSubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val out = ArrayList<TimedSubtitleCue>(cues.size * 2)
        for (cue in cues) {
            out += splitCueForMaxTwoLines(cue, frameW, frameH, fontSizeSp)
        }
        return out
    }

    /**
     * Splits a single narration cue into 1 or more <= 2-line timed sub-cues whose timestamps
     * span [cue.startUs, cue.endUs] contiguously in proportion to spoken text length.
     */
    fun splitCueForMaxTwoLines(
        cue: TimedSubtitleCue,
        frameW: Int,
        frameH: Int,
        fontSizeSp: Float
    ): List<TimedSubtitleCue> {
        val cleaned = normalizeText(cue.text)
        if (cleaned.isEmpty()) return emptyList()

        val maxUnits = maxVisualUnitsForTwoLines(frameW, frameH, fontSizeSp)
        val chunks = splitTextIntoChunks(cleaned, maxUnits)
        if (chunks.size <= 1) {
            val singleText = chunks.firstOrNull().orEmpty()
            return if (singleText.isEmpty()) emptyList() else listOf(cue.copy(text = singleText))
        }

        val startUs = cue.startUs
        val endUs = cue.endUs.coerceAtLeast(startUs + chunks.size * 10_000L)
        val totalDurUs = (endUs - startUs).coerceAtLeast(10_000L)

        val weights = chunks.map { chunk -> spokenWeight(chunk).coerceAtLeast(1.0) }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        val result = ArrayList<TimedSubtitleCue>(chunks.size)
        var cursorUs = startUs
        var cumulativeWeight = 0.0
        for (i in chunks.indices) {
            cumulativeWeight += weights[i]
            val chunkEndUs = if (i == chunks.lastIndex) {
                endUs
            } else {
                val target = startUs + ((cumulativeWeight / totalWeight) * totalDurUs).roundToLong()
                val remaining = chunks.lastIndex - i
                target.coerceIn(cursorUs + 10_000L, (endUs - remaining * 10_000L).coerceAtLeast(cursorUs + 10_000L))
            }
            result += TimedSubtitleCue(
                startUs = cursorUs,
                endUs = chunkEndUs,
                text = chunks[i]
            )
            cursorUs = chunkEndUs
        }
        return result
    }

    /**
     * Returns the first balanced <= 2-line chunk of a sample subtitle string for live preview.
     */
    fun previewTwoLineSample(
        rawText: String,
        aspectRatio: Float,
        fontSizeSp: Float
    ): String {
        val cleaned = normalizeText(rawText)
        if (cleaned.isEmpty()) return ""
        val simH = 720
        val simW = (simH * aspectRatio.coerceIn(0.45f, 2.4f)).roundToInt().coerceAtLeast(320)
        val maxUnits = maxVisualUnitsForTwoLines(simW, simH, fontSizeSp)
        return splitTextIntoChunks(cleaned, maxUnits).firstOrNull().orEmpty()
    }

    /**
     * Aspect-aware visual cluster capacity for 2 comfortable subtitle lines.
     * Portrait 9:16 gets a tighter per-cue budget (~32 units at 20sp) so captions stay crisp
     * and readable on mobile vertical screens; Landscape 16:9 gets ~54 units at 20sp.
     */
    internal fun maxVisualUnitsForTwoLines(
        frameW: Int,
        frameH: Int,
        fontSizeSp: Float
    ): Int {
        val safeW = frameW.coerceAtLeast(128).toFloat()
        val safeH = frameH.coerceAtLeast(128).toFloat()
        val aspect = (safeW / safeH).coerceIn(0.45f, 2.4f)
        // Smooth interpolation from 9:16 (0.5625) to 16:9 (1.7778)
        val t = ((aspect - 0.5625f) / (1.7778f - 0.5625f)).coerceIn(0f, 1f)
        val baseUnitsAt20Sp = 32f + (54f - 32f) * t
        val sizeScale = (20f / fontSizeSp.coerceIn(12f, 34f)).coerceIn(0.55f, 1.50f)
        return (baseUnitsAt20Sp * sizeScale).roundToInt().coerceIn(14, 72)
    }

    internal fun splitTextIntoChunks(text: String, maxUnits: Int): List<String> {
        val cleaned = normalizeText(text)
        if (cleaned.isEmpty()) return emptyList()

        val tokens = tokenizeSyllableSafe(cleaned)
        if (tokens.isEmpty()) return emptyList()

        val totalUnits = tokens.sumOf { it.visualUnits }
        if (totalUnits <= maxUnits) {
            return listOf(joinTokens(tokens))
        }

        val chunks = mutableListOf<String>()
        var idx = 0
        var remainingUnits = totalUnits
        var remainingChunks = ceil(totalUnits.toDouble() / maxUnits.toDouble()).toInt().coerceAtLeast(2)

        while (idx < tokens.size) {
            if (remainingUnits <= maxUnits || remainingChunks <= 1) {
                chunks += joinTokens(tokens.subList(idx, tokens.size))
                break
            }

            val idealUnits = (remainingUnits.toFloat() / remainingChunks.toFloat())
                .coerceAtMost(maxUnits.toFloat())
            val minAccept = (idealUnits * 0.52f).coerceAtLeast(6f)
            val maxAccept = maxUnits.toFloat()

            var bestEnd = -1
            var bestScore = Float.NEGATIVE_INFINITY
            var accUnits = 0

            var j = idx
            while (j < tokens.size) {
                accUnits += tokens[j].visualUnits
                if (j > idx && accUnits > maxAccept) break

                val tok = tokens[j]
                val distPenalty = kotlin.math.abs(accUnits - idealUnits) / idealUnits.coerceAtLeast(1f)
                val boundaryBonus = when {
                    tok.endsSentence && accUnits >= minAccept -> 2.4f
                    tok.endsClause && accUnits >= minAccept -> 1.6f
                    tok.followedBySpace && accUnits >= minAccept -> 0.9f
                    accUnits >= minAccept -> 0.25f
                    else -> -0.5f
                }
                val score = boundaryBonus - distPenalty
                if (score > bestScore) {
                    bestScore = score
                    bestEnd = j + 1
                }
                j++
            }

            // Guarantee forward progress even if a single giant token exceeds maxUnits
            val cutEnd = if (bestEnd > idx) bestEnd else (idx + 1)
            val slice = tokens.subList(idx, cutEnd)
            val chunkText = joinTokens(slice)
            if (chunkText.isNotEmpty()) chunks += chunkText

            val consumed = slice.sumOf { it.visualUnits }
            remainingUnits = (remainingUnits - consumed).coerceAtLeast(0)
            idx = cutEnd
            remainingChunks = if (remainingUnits <= 0) {
                0
            } else {
                ceil(remainingUnits.toDouble() / maxUnits.toDouble()).toInt().coerceAtLeast(1)
            }
        }
        return chunks
    }

    /**
     * Segments text into Myanmar-syllable-safe and ASCII-word-safe tokens so combining marks,
     * stacked virama consonants, and asat finals are never split mid-syllable.
     */
    private fun tokenizeSyllableSafe(text: String): List<VisualToken> {
        val rawUnits = mutableListOf<Pair<String, Int>>() // text, visualUnits
        val n = text.length
        var i = 0

        while (i < n) {
            val ch = text[i]
            if (ch.isWhitespace() || ch == '\u200B') {
                // Mark space separator as an empty sentinel
                if (rawUnits.isNotEmpty() && rawUnits.last().first != " ") {
                    rawUnits += " " to 0
                }
                i++
                continue
            }

            // Keep ASCII/Latin word runs together (e.g. "JiroCap", "2026")
            if (isAsciiWordChar(ch)) {
                val start = i
                while (i < n && isAsciiWordChar(text[i])) i++
                val word = text.substring(start, i)
                val units = ceil(word.length * 0.58f).toInt().coerceAtLeast(1)
                rawUnits += word to units
                continue
            }

            // Myanmar or general Unicode base char + all attached combining marks & stacked virama consonants
            val start = i
            i++
            while (i < n) {
                val next = text[i]
                if (next == MYANMAR_VIRAMA) {
                    // Virama (U+1039) stacks the following consonant onto this syllable
                    i++
                    if (i < n && !text[i].isWhitespace()) i++
                } else if (isCombiningOrMyanmarDependent(next)) {
                    i++
                } else {
                    break
                }
            }
            val cluster = text.substring(start, i)
            rawUnits += cluster to 1
        }

        // Second pass: merge Asat-final clusters (consonant + U+103A) and trailing punctuation
        // onto the preceding Myanmar syllable/word token so Burmese finals never orphan on the next cue.
        val merged = mutableListOf<VisualToken>()
        for (uIdx in rawUnits.indices) {
            val (unitText, units) = rawUnits[uIdx]
            if (unitText == " ") {
                if (merged.isNotEmpty()) {
                    val last = merged.removeAt(merged.lastIndex)
                    merged += last.copy(followedBySpace = true)
                }
                continue
            }

            val isSentencePunct = isSentenceEndPunct(unitText)
            val isClausePunct = isClausePunct(unitText)
            val isClosingPunct = isClosingPunct(unitText)
            val isAsatFinal = isMyanmarAsatFinalCluster(unitText)

            if (merged.isNotEmpty() && !merged.last().followedBySpace && (isAsatFinal || isSentencePunct || isClausePunct || isClosingPunct)) {
                val prev = merged.removeAt(merged.lastIndex)
                val addUnits = if (isAsatFinal) 1 else 0
                merged += prev.copy(
                    text = prev.text + unitText,
                    visualUnits = prev.visualUnits + addUnits,
                    endsSentence = prev.endsSentence || isSentencePunct,
                    endsClause = prev.endsClause || isClausePunct
                )
            } else {
                merged += VisualToken(
                    text = unitText,
                    visualUnits = units.coerceAtLeast(1),
                    endsSentence = isSentencePunct,
                    endsClause = isClausePunct,
                    followedBySpace = false
                )
            }
        }
        return merged
    }

    private fun joinTokens(tokens: List<VisualToken>): String {
        val sb = StringBuilder()
        for (i in tokens.indices) {
            sb.append(tokens[i].text)
            if (i < tokens.lastIndex && tokens[i].followedBySpace) {
                sb.append(' ')
            }
        }
        return sb.toString().trim()
    }

    private fun spokenWeight(chunk: String): Double {
        var weight = 0.0
        for (ch in chunk) {
            when {
                ch.isWhitespace() -> weight += 0.25
                ch == '။' || ch == '.' || ch == '!' || ch == '?' -> weight += 2.6
                ch == '၊' || ch == ',' || ch == ';' -> weight += 1.4
                isCombiningOrMyanmarDependent(ch) -> weight += 0.15
                else -> weight += 1.0
            }
        }
        return weight
    }

    private fun normalizeText(raw: String): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun isAsciiWordChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '\'' || ch == '-'

    private fun isCombiningOrMyanmarDependent(ch: Char): Boolean {
        val code = ch.code
        if (code in 0x102B..0x103E) return true // Myanmar dependent vowels, medials, asat, virama, tones
        if (code in 0x1056..0x1059) return true
        if (code in 0x105E..0x1060) return true
        if (code in 0x1062..0x1064) return true
        if (code in 0x1067..0x106D) return true
        if (code in 0x1071..0x1074) return true
        if (code in 0x1082..0x108D) return true
        if (code == 0x108F || code in 0x109A..0x109D) return true
        if (code == 0x200C || code == 0x200D) return true // ZWNJ / ZWJ
        val type = Character.getType(ch)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
    }

    private fun isMyanmarAsatFinalCluster(cluster: String): Boolean {
        if (cluster.length < 2) return false
        val first = cluster[0].code
        val isMyanmarConsonant = first in 0x1000..0x1021 || first == 0x103F
        if (!isMyanmarConsonant) return false
        return cluster.indexOf(MYANMAR_ASAT) >= 1 && cluster.indexOf(MYANMAR_VIRAMA) < 0
    }

    private fun isSentenceEndPunct(s: String): Boolean =
        s.length == 1 && (s[0] == '။' || s[0] == '.' || s[0] == '!' || s[0] == '?')

    private fun isClausePunct(s: String): Boolean =
        s.length == 1 && (s[0] == '၊' || s[0] == ',' || s[0] == ';' || s[0] == ':')

    private fun isClosingPunct(s: String): Boolean =
        s.length == 1 && (s[0] == ')' || s[0] == ']' || s[0] == '”' || s[0] == '’' || s[0] == '"' || s[0] == '»')

    private const val MYANMAR_VIRAMA = '\u1039'
    private const val MYANMAR_ASAT = '\u103A'
}
