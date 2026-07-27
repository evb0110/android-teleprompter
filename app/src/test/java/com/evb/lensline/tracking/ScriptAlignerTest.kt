package com.evb.lensline.tracking

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScriptAlignerTest {
    @Test
    fun partialResultsAdvanceWithHysteresisAndPauseDoesNothing() {
        val aligner = alignerFor("hello and welcome to this short camera test")

        val first = aligner.align("hello and welcome")
        assertEquals(0, first.position)

        val corroborated = aligner.align("hello and welcome to")
        assertTrue(corroborated.position in 3..4)
        val pausedPosition = aligner.currentPosition()

        assertEquals(pausedPosition, aligner.currentPosition())
    }

    @Test
    fun skippedWordsRecoverWithoutOneLargeJump() {
        val aligner = alignerFor(
            "start here with a calm opening sentence " +
                "this whole middle section may be deliberately skipped " +
                "now recover on this distinctive closing phrase for everyone",
        )
        aligner.align("start here with a calm")
        aligner.align("start here with a calm opening")
        val beforeSkip = aligner.currentPosition()

        aligner.align("now recover on this distinctive closing")
        assertEquals(beforeSkip, aligner.currentPosition())
        aligner.align("now recover on this distinctive closing phrase", isFinal = true)

        val afterSkip = aligner.currentPosition()
        assertTrue(afterSkip > beforeSkip)
        assertTrue(afterSkip - beforeSkip <= 12)
    }

    @Test
    fun repeatedPhrasePrefersTheNearestOccurrence() {
        val words = "today we explain the camera first then pause and today we explain the audio clearly"
        val aligner = alignerFor(words)
        aligner.align("today we explain the camera")
        aligner.align("today we explain the camera first")
        val afterFirst = aligner.currentPosition()

        aligner.align("today we explain the audio")
        aligner.align("today we explain the audio clearly")

        assertTrue(aligner.currentPosition() > afterFirst)
        assertTrue(aligner.currentPosition() <= ScriptNormalizer.normalizeWords(words).size)
    }

    @Test
    fun recognitionCorrectionCannotMoveBackward() {
        val aligner = alignerFor("one two three four five six seven eight nine ten")
        aligner.align("one two three four")
        aligner.align("one two three four five")
        val committed = aligner.currentPosition()

        repeat(3) {
            aligner.align("one two")
        }

        assertEquals(committed, aligner.currentPosition())
    }

    @Test
    fun unrelatedResultCannotJumpAhead() {
        val aligner = alignerFor(
            "welcome to my video where we carefully demonstrate a private offline teleprompter",
        )

        repeat(3) {
            val update = aligner.align("purple elephants dance silently")
            assertEquals(0, update.position)
        }
    }

    @Test
    fun smallParaphraseStillTracks() {
        val aligner = alignerFor("this practical offline camera follows the words in my prepared script")

        aligner.align("this useful offline camera follows words")
        val result = aligner.align("this useful offline camera follows the words in my prepared script")

        assertTrue(result.position >= 7)
    }

    @Test
    fun swallowedArticlesAndFunctionWordsDoNotBreakTracking() {
        val aligner = alignerFor(
            "the mayor of Bordeaux has said he is bracing for all eventualities",
        )

        aligner.align("mayor Bordeaux said bracing")
        val result = aligner.align("mayor Bordeaux said he is bracing all eventualities")

        assertTrue(result.position >= 7)
    }

    @Test
    fun repeatedDistinctiveNearbyAnchorCanRecover() {
        val aligner = alignerFor(
            "skip to content wildfire now nine miles from the city",
        )

        aligner.align("content")
        aligner.align("content uh")
        val result = aligner.align("content uh noise")

        assertTrue(result.position in 1..8)
    }

    @Test
    fun repeatedCommonWordCannotActAsSingleAnchor() {
        val aligner = alignerFor(
            "the mayor of the city will explain the situation",
        )

        repeat(5) {
            aligner.align("the")
        }

        assertEquals(0, aligner.currentPosition())
    }

    @Test
    fun manualCorrectionCanMoveBackwardAndForward() {
        val aligner = alignerFor("zero one two three four five six seven eight nine")
        aligner.adjustManually(8)
        assertEquals(8, aligner.currentPosition())
        aligner.adjustManually(-5)
        assertEquals(3, aligner.currentPosition())
        aligner.adjustManually(100)
        assertEquals(10, aligner.currentPosition())
    }

    private fun alignerFor(script: String) = ScriptAligner(
        scriptWords = ScriptNormalizer.normalizeWords(script),
        sensitivity = 55,
    )
}
