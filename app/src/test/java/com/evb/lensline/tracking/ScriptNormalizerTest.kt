package com.evb.lensline.tracking

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScriptNormalizerTest {
    @Test
    fun punctuationCapitalizationAndSmartApostrophesNormalize() {
        assertEquals(
            listOf("hello", "i", "am", "ready", "are", "not", "you"),
            ScriptNormalizer.normalizeWords("Hello— I’m READY; aren’t you?"),
        )
    }

    @Test
    fun recognitionVariationsShareCanonicalWords() {
        assertEquals(
            ScriptNormalizer.normalizeWords("I am going to do it because I want to"),
            ScriptNormalizer.normalizeWords("I'm gonna do it 'cause I wanna"),
        )
    }

    @Test
    fun expandedTokensRetainSourceRange() {
        val script = "We can't stop."
        val document = ScriptDocument.from(script)
        val cannot = document.tokens.filter { it.value == "can" || it.value == "not" }

        assertEquals(2, cannot.size)
        assertTrue(cannot.all { script.substring(it.sourceStart, it.sourceEnd) == "can't" })
    }

    @Test
    fun pastedBlankLinesCollapseToSingleLineBreaks() {
        val document = ScriptDocument.from("First line.\n\n   \nSecond line.\r\n\r\nThird line.")

        assertEquals("First line.\nSecond line.\nThird line.", document.original)
        assertEquals(
            listOf("first", "line", "second", "line", "third", "line"),
            document.tokens.map { it.value },
        )
    }
}
