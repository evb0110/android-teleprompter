package com.evb.lensline.tracking

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class AlignmentUpdate(
    val position: Int,
    val changed: Boolean,
    val confidence: Float,
    val matchedWords: Int,
)

/**
 * Aligns changing partial ASR hypotheses against a bounded forward script window.
 *
 * Position is monotonic for speech updates. Only [adjustManually] may move it backward.
 * Multi-word forward jumps need corroboration from two hypotheses, and every accepted
 * update is capped so a single bad result cannot skip a large section.
 */
class ScriptAligner(
    private val scriptWords: List<String>,
    sensitivity: Int = 55,
) {
    private val threshold = 0.69f - sensitivity.coerceIn(0, 100) * 0.0027f
    private var position = 0
    private var pendingPosition = -1
    private var pendingSupport = 0

    fun currentPosition(): Int = position

    fun align(transcript: String, isFinal: Boolean = false): AlignmentUpdate {
        val recognized = ScriptNormalizer.normalizeWords(transcript).takeLast(MAX_RECOGNIZED_WORDS)
        if (recognized.isEmpty() || scriptWords.isEmpty() || position >= scriptWords.size) {
            return unchanged()
        }

        val match = findBestMatch(recognized) ?: return unchanged()
        val proposed = match.endExclusive.coerceAtMost(scriptWords.size)
        val advance = proposed - position

        val minimumMatches = when {
            advance <= 1 -> 1
            advance <= 7 -> 2
            else -> 3
        }
        val confirmedSequence = match.matches >= minimumMatches &&
            (match.matches > 1 || match.distinctiveMatches > 0)
        val cautiousSingleAnchor = advance in 1..SINGLE_ANCHOR_MAX_ADVANCE &&
            match.matches == 1 &&
            match.distinctiveMatches == 1 &&
            match.confidence >= SINGLE_ANCHOR_CONFIDENCE
        if (
            advance <= 0 ||
            (!confirmedSequence && !cautiousSingleAnchor) ||
            match.confidence < threshold
        ) {
            decayPending()
            return unchanged(match.confidence, match.matches)
        }

        if (confirmedSequence && advance <= 2 && match.confidence >= threshold + 0.05f) {
            return accept(proposed, match)
        }

        val extendsGrowingPartial = pendingPosition >= 0 &&
            proposed >= pendingPosition &&
            proposed - pendingPosition <= 8 &&
            match.matches >= 3
        val stableDistance = if (cautiousSingleAnchor) 1 else 3
        if (
            pendingPosition >= 0 &&
            (abs(pendingPosition - proposed) <= stableDistance || extendsGrowingPartial)
        ) {
            pendingPosition = max(pendingPosition, proposed)
            pendingSupport += 1
        } else {
            pendingPosition = proposed
            pendingSupport = 1
        }

        val stronglyFinal = isFinal &&
            match.matches >= 3 &&
            match.confidence >= threshold + 0.12f
        val requiredSupport = if (cautiousSingleAnchor) 3 else 2
        if (pendingSupport >= requiredSupport || stronglyFinal) {
            return accept(pendingPosition, match)
        }

        return unchanged(match.confidence, match.matches)
    }

    fun adjustManually(deltaWords: Int): AlignmentUpdate {
        val old = position
        position = (position + deltaWords).coerceIn(0, scriptWords.size)
        pendingPosition = -1
        pendingSupport = 0
        return AlignmentUpdate(
            position = position,
            changed = position != old,
            confidence = 1f,
            matchedWords = 0,
        )
    }

    private fun accept(proposed: Int, match: Match): AlignmentUpdate {
        val old = position
        position = min(proposed, position + MAX_ACCEPTED_ADVANCE)
        pendingPosition = -1
        pendingSupport = 0
        return AlignmentUpdate(position, position != old, match.confidence, match.matches)
    }

    private fun findBestMatch(recognized: List<String>): Match? {
        val windowStart = max(0, position - LOOK_BEHIND)
        val windowEnd = min(scriptWords.size, position + LOOK_AHEAD)
        val script = scriptWords.subList(windowStart, windowEnd)
        if (script.isEmpty()) return null

        val rows = recognized.size + 1
        val columns = script.size + 1
        val scores = Array(rows) { FloatArray(columns) }
        val moves = Array(rows) { ByteArray(columns) }
        var bestI = 0
        var bestJ = 0
        var bestAdjustedScore = 0f

        for (i in 1 until rows) {
            for (j in 1 until columns) {
                val similarity = wordSimilarity(recognized[i - 1], script[j - 1])
                val diagonal = scores[i - 1][j - 1] +
                    if (similarity >= WORD_MATCH_THRESHOLD) 2f * similarity else -1.25f
                val recognizedExtra = scores[i - 1][j] -
                    if (isSkippable(recognized[i - 1])) 0.12f else 0.62f
                val scriptSkipped = scores[i][j - 1] -
                    if (isSkippable(script[j - 1])) 0.06f else 0.48f
                val best = max(0f, max(diagonal, max(recognizedExtra, scriptSkipped)))
                scores[i][j] = best
                moves[i][j] = when (best) {
                    0f -> 0
                    diagonal -> 1
                    recognizedExtra -> 2
                    else -> 3
                }

                val absoluteEnd = windowStart + j
                val distancePenalty = max(0, absoluteEnd - position - 8) * 0.035f
                val trailingRecognitionPenalty = (recognized.size - i) * 0.16f
                val adjusted = best - distancePenalty - trailingRecognitionPenalty
                if (adjusted > bestAdjustedScore) {
                    bestAdjustedScore = adjusted
                    bestI = i
                    bestJ = j
                }
            }
        }

        if (bestI == 0 || bestJ == 0) return null

        var i = bestI
        var j = bestJ
        var matches = 0
        var distinctiveMatches = 0
        var similaritySum = 0f
        var consumedRecognition = 0
        var consumedScript = 0
        while (i > 0 && j > 0 && scores[i][j] > 0f) {
            when (moves[i][j].toInt()) {
                1 -> {
                    val similarity = wordSimilarity(recognized[i - 1], script[j - 1])
                    if (similarity >= WORD_MATCH_THRESHOLD) {
                        matches += 1
                        similaritySum += similarity
                        if (
                            !isSkippable(recognized[i - 1]) &&
                            !isSkippable(script[j - 1]) &&
                            max(recognized[i - 1].length, script[j - 1].length) >= 4
                        ) {
                            distinctiveMatches += 1
                        }
                    }
                    i -= 1
                    j -= 1
                    consumedRecognition += 1
                    consumedScript += 1
                }

                2 -> {
                    i -= 1
                    consumedRecognition += 1
                }

                3 -> {
                    j -= 1
                    consumedScript += 1
                }

                else -> break
            }
        }

        if (matches == 0) return null
        val coverageBase = max(1, min(consumedRecognition, consumedScript))
        val coverage = matches.toFloat() / coverageBase
        val averageSimilarity = similaritySum / matches
        val confidence = (averageSimilarity * 0.68f + coverage * 0.32f).coerceIn(0f, 1f)
        return Match(
            endExclusive = windowStart + bestJ,
            matches = matches,
            distinctiveMatches = distinctiveMatches,
            confidence = confidence,
        )
    }

    private fun decayPending() {
        pendingSupport = max(0, pendingSupport - 1)
        if (pendingSupport == 0) pendingPosition = -1
    }

    private fun unchanged(confidence: Float = 0f, matches: Int = 0) = AlignmentUpdate(
        position = position,
        changed = false,
        confidence = confidence,
        matchedWords = matches,
    )

    private fun wordSimilarity(first: String, second: String): Float {
        if (first == second) return 1f
        if (first.length <= 2 || second.length <= 2) return 0f
        val distance = levenshtein(first, second)
        return 1f - distance.toFloat() / max(first.length, second.length)
    }

    private fun isSkippable(word: String): Boolean = word in SKIPPABLE_WORDS

    private fun levenshtein(first: String, second: String): Int {
        var previous = IntArray(second.length + 1) { it }
        for (i in first.indices) {
            val current = IntArray(second.length + 1)
            current[0] = i + 1
            for (j in second.indices) {
                current[j + 1] = min(
                    min(current[j] + 1, previous[j + 1] + 1),
                    previous[j] + if (first[i] == second[j]) 0 else 1,
                )
            }
            previous = current
        }
        return previous[second.length]
    }

    private data class Match(
        val endExclusive: Int,
        val matches: Int,
        val distinctiveMatches: Int,
        val confidence: Float,
    )

    private companion object {
        const val LOOK_BEHIND = 5
        const val LOOK_AHEAD = 52
        const val MAX_RECOGNIZED_WORDS = 20
        const val MAX_ACCEPTED_ADVANCE = 12
        const val SINGLE_ANCHOR_MAX_ADVANCE = 8
        const val SINGLE_ANCHOR_CONFIDENCE = 0.9f
        const val WORD_MATCH_THRESHOLD = 0.72f
        val SKIPPABLE_WORDS = setOf(
            "a",
            "an",
            "the",
            "and",
            "or",
            "but",
            "of",
            "to",
            "for",
            "in",
            "on",
            "at",
            "is",
            "are",
            "was",
            "were",
        )
    }
}
