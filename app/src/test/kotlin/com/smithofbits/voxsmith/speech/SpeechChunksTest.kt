package com.smithofbits.voxsmith.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechChunksTest {

    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"

    private fun assertChunkContract(text: String, maxChars: Int): List<String> {
        val chunks = speechChunks(text, maxChars).toList()
        assertTrue("chunks must be nonblank", chunks.all { it.isNotBlank() })
        assertTrue("chunks must respect UTF-16 ceiling", chunks.all { it.length <= maxChars })
        assertEquals(text, chunks.joinToString(""))
        return chunks
    }

    private fun assertNoSplitSurrogates(chunks: List<String>) {
        for (chunk in chunks) {
            assertFalse(chunk.first() in '\uDC00'..'\uDFFF')
            assertFalse(chunk.last() in '\uD800'..'\uDBFF')
        }
    }

    private fun assertRejected(text: String, maxChars: Int) {
        try {
            speechChunks(text, maxChars).toList()
            assertTrue("expected rejection for maxChars=$maxChars", false)
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun emptyAndWhitespaceOnlyInputsProduceNoChunks() {
        assertTrue(speechChunks("", 50).toList().isEmpty())
        assertTrue(speechChunks("   \n\t\r\n ", 600).toList().isEmpty())
        assertTrue(speechChunks(" \n\t ", 1).toList().isEmpty())
    }

    @Test
    fun rejectsInvalidOrTooSmallLimits() {
        assertRejected("hello", 0)
        assertRejected("😀", 1)
    }

    @Test
    fun neverAbandonsRemainderWhenWhitespaceCannotFit() {
        val oneChar = speechChunks("one two three", 1).toList()
        assertTrue(oneChar.all { it.isNotBlank() && it.length <= 1 })
        assertEquals("onetwothree", oneChar.joinToString(""))

        val gap = "a" + " ".repeat(1_500) + "important ending"
        val gapChunks = speechChunks(gap, 600).toList()
        assertTrue(gapChunks.all { it.isNotBlank() && it.length <= 600 })
        assertTrue(gapChunks.first().startsWith("a"))
        assertTrue(gapChunks.last().endsWith("important ending"))
        assertTrue(gapChunks.joinToString("").endsWith("important ending"))
    }

    @Test
    fun retainsSeparatorBeforeOversizedGraphemes() {
        val familyText = "abcdefgh $family ends."
        val familyChunks = assertChunkContract(familyText, 8)
        assertTrue(familyChunks.any { it.startsWith(" ") })

        val oversized = "e" + "\u0301".repeat(700)
        val longText = "a".repeat(600) + " " + oversized
        val longChunks = assertChunkContract(longText, 600)
        assertTrue(longChunks.size > 1)
        assertTrue(longChunks.any { it.startsWith(" ") })
    }

    @Test
    fun splitsAtEnglishGreekPunctuationAndClosingQuotes() {
        assertEquals(
            listOf("Alpha one. Beta two. ", "Gamma three."),
            speechChunks("Alpha one. Beta two. Gamma three.", 21).toList(),
        )
        assertEquals(
            listOf("She said, \"Stop.\" ", "He ran."),
            speechChunks("She said, \"Stop.\" He ran.", 19).toList(),
        )
        assertEquals(
            listOf("Μία δύο. ", "Τρία\u037E ", "Τέσσερα\u0387 ", "Πέντε."),
            speechChunks("Μία δύο. Τρία\u037E Τέσσερα\u0387 Πέντε.", 10).toList(),
        )
        assertEquals(
            listOf("First part; ", "then more. ", "Done."),
            speechChunks("First part; then more. Done.", 14).toList(),
        )
        assertEquals(
            listOf("One. ", "Two. ", "Three."),
            assertChunkContract("One. Two. Three.", 8),
        )
    }

    @Test
    fun prefersLineBreaksWhitespaceAndSafeTokenSplits() {
        assertEquals(
            listOf("Line one\n", "Line two\n", "Line three"),
            speechChunks("Line one\nLine two\nLine three", 12).toList(),
        )
        assertEquals(
            listOf("aa bb ", "cc dd ", "ee ff ", "gg hh ", "ii jj"),
            speechChunks("aa bb cc dd ee ff gg hh ii jj", 8).toList(),
        )
        assertEquals(
            listOf("alpha beta ", "gamma delta ", "epsilon zeta ", "eta theta"),
            speechChunks("alpha beta gamma delta epsilon zeta eta theta", 15).toList(),
        )
        assertEquals(
            listOf("ab", "cd", "ef", "gh"),
            speechChunks("abcdefgh", 2).toList(),
        )
    }

    @Test
    fun preservesArbitraryWhitespaceExactlyWithoutBlankChunks() {
        val text = "  alpha\tbeta \n\n gamma  "
        val chunks = assertChunkContract(text, 8)
        assertEquals(listOf("  alpha\t", "beta \n\n ", "gamma  "), chunks)

        val spaced = "  hi  "
        assertEquals(listOf("  h", "i  "), assertChunkContract(spaced, 5))
        assertEquals(listOf(text), assertChunkContract(text, 600))
    }

    @Test
    fun roundTripsLengthsBelowAtAndAboveOldSpeechLimit() {
        val below = (1..240).joinToString(" ") { "word" }
        val exact = "word ".repeat(239) + "wordx"
        val over = "word ".repeat(240) + "extra"
        assertEquals(1_199, below.length)
        assertEquals(1_200, exact.length)
        assertEquals(1_205, over.length)

        assertTrue(assertChunkContract(below, 600).size > 1)
        assertTrue(assertChunkContract(exact, 600).size > 1)
        assertTrue(assertChunkContract(over, 600).size > 1)

        assertEquals(listOf(below), assertChunkContract(below, 1_200))
        assertEquals(listOf(exact), assertChunkContract(exact, 1_200))
        assertTrue(assertChunkContract(over, 1_200).size > 1)
    }

    @Test
    fun chunksFiveSyntheticStoriesWithNaturalBreaks() {
        val stories = (1..5).map { i ->
            "Story $i begins with a calm morning in a small harbor town. " +
                "A baker checks the ovens, a ferry sounds its horn, and children carry " +
                "folded notes along the stone wall while gulls circle above the water. " +
                "By noon the market fills with music, fresh bread, and bright baskets of fruit and cheese."
        }
        assertTrue(stories.all { it.length in 275..300 })
        val prepared = prepareSpeech(stories.joinToString("\n\n"))
        assertEquals(stories.joinToString("\n"), prepared)

        val chunks = assertChunkContract(prepared, 600)
        assertEquals(
            listOf(
                stories[0] + "\n" + stories[1] + "\n",
                stories[2] + "\n" + stories[3] + "\n",
                stories[4],
            ),
            chunks,
        )
        assertTrue(assertChunkContract(prepared, 1_200).size > 1)
    }

    @Test
    fun keepsNumberedItemsWholeInOrder() {
        val raw = (1..12).joinToString("\n") { i -> "$i. Item ${i.toString().padStart(2, '0')} is here." }
        val expectedLines = (1..12).map { i -> "Item ${i.toString().padStart(2, '0')} is here." }
        val prepared = prepareSpeech(raw)
        assertEquals(expectedLines.joinToString("\n"), prepared)

        val chunks = assertChunkContract(prepared, 55)
        assertEquals(
            listOf(
                expectedLines.subList(0, 3).joinToString("\n") + "\n",
                expectedLines.subList(3, 6).joinToString("\n") + "\n",
                expectedLines.subList(6, 9).joinToString("\n") + "\n",
                expectedLines.subList(9, 12).joinToString("\n"),
            ),
            chunks,
        )
        assertTrue(chunks.dropLast(1).all { it.endsWith("\n") })
    }

    @Test
    fun chunksLongUnpunctuatedTokensAndSentences() {
        val alphabet = "abcdefghijklmnopqrstuvwxyz"
        val token = alphabet.repeat(20)
        val tokenChunks = assertChunkContract(token, 26)
        assertEquals(List(20) { alphabet }, tokenChunks)

        val sentence = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen"
        val sentenceChunks = assertChunkContract(sentence, 18)
        assertTrue(sentenceChunks.size > 1)
        assertTrue(sentenceChunks.dropLast(1).all { it.endsWith(" ") })
        val words = sentence.split(" ").toSet()
        assertTrue(sentenceChunks.all { chunk -> chunk.trimEnd().split(" ").all { it in words } })
    }

    @Test
    fun preservesSurrogatesZwjAndCombiningGraphemes() {
        val smile = "\uD83D\uDE00"
        val emojiText = smile.repeat(20)
        val emojiChunks = assertChunkContract(emojiText, 7)
        assertNoSplitSurrogates(emojiChunks)
        assertTrue(emojiChunks.dropLast(1).all { it.length == 6 })
        assertEquals(4, emojiChunks.last().length)

        val familyText = "abcd" + family.repeat(10)
        val familyChunks = assertChunkContract(familyText, 14)
        assertNoSplitSurrogates(familyChunks)
        assertTrue(familyChunks.none { it.startsWith("\u200D") || it.endsWith("\u200D") })
        assertEquals(listOf("abcd") + List(10) { family }, familyChunks)

        val combining = "a\u0301".repeat(20)
        val combiningChunks = assertChunkContract(combining, 7)
        assertTrue(combiningChunks.none { it.startsWith("\u0301") })
        assertTrue(combiningChunks.dropLast(1).all { it == "a\u0301".repeat(3) })
        assertEquals("a\u0301".repeat(2), combiningChunks.last())
    }

    @Test
    fun chunksMixedEnglishGreekEmojiDeterministicallyInOrder() {
        val raw = "English line one.\n" +
            "Ελληνική γραμμή δύο\u037E\n" +
            "Third line with \uD83D\uDE00 emoji and $family family.\n" +
            "Τέταρτη γραμμή\u0387"
        val prepared = prepareSpeech(raw)
        val expected = "English line one.\n" +
            "Ελληνική γραμμή δύο\u037E\n" +
            "Third line with \uD83D\uDE00 emoji and $family family.\n" +
            "Τέταρτη γραμμή\u0387"
        assertEquals(expected, prepared)

        val sequence = speechChunks(prepared, 24)
        val first = sequence.toList()
        val second = sequence.toList()
        assertEquals(first, second)
        assertEquals(prepared, first.joinToString(""))
        assertTrue(first.all { it.isNotBlank() && it.length <= 24 })
        assertNoSplitSurrogates(first)
        assertTrue(first.none { it.startsWith("\u200D") || it.endsWith("\u200D") })
        assertEquals("English line one.\n", first.first())
        assertEquals("Ελληνική γραμμή δύο\u037E\n", first[1])
        assertTrue(first.last().endsWith("\u0387"))
    }

    @Test
    fun handlesFiveTwentyAndBeyondOldInputLimitsWithLargeAndSmallLimits() {
        val fiveK = "word ".repeat(999) + "word."
        val twentyK = "word ".repeat(3_999) + "word."
        assertEquals(5_000, fiveK.length)
        assertEquals(20_000, twentyK.length)
        assertEquals(fiveK, prepareSpeech(fiveK))
        assertEquals(twentyK, prepareSpeech(twentyK))

        val fiveChunks = assertChunkContract(fiveK, 600)
        assertTrue(fiveChunks.size > 1)
        assertTrue(assertChunkContract(fiveK, 50).size > 1)
        assertEquals(listOf(fiveK), assertChunkContract(fiveK, 5_000))

        val twentyChunks = assertChunkContract(twentyK, 600)
        assertTrue(twentyChunks.size > 1)
        assertTrue(assertChunkContract(twentyK, 4_096).size > 1)
        assertEquals(listOf(twentyK), assertChunkContract(twentyK, 20_000))

        val hugeRaw = "Start. " + "word ".repeat(7_000) + "End."
        val prepared = prepareSpeech(hugeRaw)
        assertEquals("Start. " + "word ".repeat(6_999) + "word End.", prepared)
        assertTrue(prepared.length > 32_768)
        val hugeChunks = assertChunkContract(prepared, 600)
        assertTrue(hugeChunks.size > 1)
        assertTrue(hugeChunks.first().startsWith("Start. "))
        assertTrue(hugeChunks.last().endsWith("End."))
        assertTrue(assertChunkContract(prepared, 4_096).size > 1)
    }

    @Test
    fun dropsFenceSpanningOldInputLimitBeforeChunking() {
        val fenceBody = "val secret = 1\n".repeat(2_500)
        val raw = "Before.\n```kotlin\n" + fenceBody + "```\nAfter.\n" +
            "word ".repeat(7_000) + "\nDone."
        assertTrue(raw.length > 32_768)
        val prepared = prepareSpeech(raw)
        assertTrue(prepared.startsWith("Before.\nAfter.\nword "))
        assertTrue(prepared.endsWith("word\nDone."))
        assertFalse(prepared.contains("secret"))
        assertFalse(prepared.contains("```"))

        val chunks = assertChunkContract(prepared, 600)
        assertEquals("Before.\nAfter.\n", chunks.first())
        assertTrue(chunks.last().endsWith("Done."))
        assertTrue(chunks.none { it.contains("secret") })
    }
}
