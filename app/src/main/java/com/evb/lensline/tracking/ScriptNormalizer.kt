package com.evb.lensline.tracking

import java.util.Locale

data class ScriptToken(
    val value: String,
    val sourceStart: Int,
    val sourceEnd: Int,
)

data class ScriptDocument(
    val original: String,
    val tokens: List<ScriptToken>,
) {
    companion object {
        fun from(text: String): ScriptDocument {
            val displayText = ScriptNormalizer.compactDisplayText(text)
            return ScriptDocument(
                original = displayText,
                tokens = ScriptNormalizer.tokenizeScript(displayText),
            )
        }
    }
}

object ScriptNormalizer {
    private val wordPattern = Regex("""[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)*""")
    private val blankLinePattern = Regex("""[ \t]*\n[ \t]*(?:\n[ \t]*)+""")

    private val wholeWordExpansions = mapOf(
        "ain't" to listOf("is", "not"),
        "aren't" to listOf("are", "not"),
        "can't" to listOf("can", "not"),
        "cannot" to listOf("can", "not"),
        "couldn't" to listOf("could", "not"),
        "didn't" to listOf("did", "not"),
        "doesn't" to listOf("does", "not"),
        "don't" to listOf("do", "not"),
        "hadn't" to listOf("had", "not"),
        "hasn't" to listOf("has", "not"),
        "haven't" to listOf("have", "not"),
        "isn't" to listOf("is", "not"),
        "shouldn't" to listOf("should", "not"),
        "wasn't" to listOf("was", "not"),
        "weren't" to listOf("were", "not"),
        "won't" to listOf("will", "not"),
        "wouldn't" to listOf("would", "not"),
        "i'm" to listOf("i", "am"),
        "i've" to listOf("i", "have"),
        "i'll" to listOf("i", "will"),
        "i'd" to listOf("i", "would"),
        "it's" to listOf("it", "is"),
        "that's" to listOf("that", "is"),
        "there's" to listOf("there", "is"),
        "here's" to listOf("here", "is"),
        "what's" to listOf("what", "is"),
        "who's" to listOf("who", "is"),
        "let's" to listOf("let", "us"),
        "gonna" to listOf("going", "to"),
        "wanna" to listOf("want", "to"),
        "gotta" to listOf("got", "to"),
        "lemme" to listOf("let", "me"),
        "kinda" to listOf("kind", "of"),
        "sorta" to listOf("sort", "of"),
        "cause" to listOf("because"),
        "cuz" to listOf("because"),
        "ok" to listOf("okay"),
        "yeah" to listOf("yes"),
    )

    fun tokenizeScript(text: String): List<ScriptToken> = buildList {
        wordPattern.findAll(text).forEach { match ->
            expand(canonical(match.value)).forEach { normalized ->
                add(
                    ScriptToken(
                        value = normalized,
                        sourceStart = match.range.first,
                        sourceEnd = match.range.last + 1,
                    ),
                )
            }
        }
    }

    fun normalizeWords(text: String): List<String> = buildList {
        wordPattern.findAll(text).forEach { match ->
            addAll(expand(canonical(match.value)))
        }
    }

    fun compactDisplayText(text: String): String = text
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace(blankLinePattern, "\n")

    private fun canonical(word: String): String = word
        .lowercase(Locale.US)
        .replace('’', '\'')
        .trim('\'')

    private fun expand(word: String): List<String> {
        wholeWordExpansions[word]?.let { return it }

        return when {
            word.endsWith("n't") && word.length > 3 -> {
                val stem = when (val rawStem = word.dropLast(3)) {
                    "ca" -> "can"
                    "wo" -> "will"
                    "sha" -> "shall"
                    else -> rawStem
                }
                listOf(stem, "not")
            }

            word.endsWith("'re") -> listOf(word.dropLast(3), "are")
            word.endsWith("'ve") -> listOf(word.dropLast(3), "have")
            word.endsWith("'ll") -> listOf(word.dropLast(3), "will")
            word.endsWith("'d") -> listOf(word.dropLast(2), "would")
            word.endsWith("'m") -> listOf(word.dropLast(2), "am")
            else -> listOf(word.replace("'", ""))
        }.filter { it.isNotBlank() }
    }
}
