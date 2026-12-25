package com.smithofbits.voxsmith.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrepareSpeechTest {

    private val secretMarkers = listOf(
        "Visible. Follow up with api_key=", "Visible. Follow up with password=",
        "Visible. Authorization: Bearer ", "The password is ", "The access token is ",
    )

    @Test
    fun retainsEnglishGreekHeadingsListsLinksAndShortTerms() {
        assertEquals("Hello, world!", prepareSpeech("Hello, world!"))
        assertEquals("Γεια σου κόσμε. Τι κάνεις;", prepareSpeech("Γεια σου κόσμε. Τι κάνεις;"))

        val result = prepareSpeech(
            "# Summary\n\n" +
                "- First item\n" +
                "- Second item\n\n" +
                "Δείτε [την τεκμηρίωση](https://example.gr/docs)."
        )
        assertTrue(result.contains("Summary"))
        assertTrue(result.contains("First item"))
        assertTrue(result.contains("Second item"))
        assertTrue(result.contains("Δείτε την τεκμηρίωση."))
        assertFalse(result.contains("#"))
        assertFalse(result.contains("- "))
        assertFalse(result.contains("https://"))
        assertFalse(result.contains("]("))

        val terms = prepareSpeech("Use `prepareSpeech`, `snake_case`, and `HTTP 404`.")
        assertTrue(terms.contains("prepareSpeech"))
        assertTrue(terms.contains("snake_case"))
        assertTrue(terms.contains("HTTP 404"))
        assertFalse(terms.contains("`"))
    }

    @Test
    fun dropsLongAndCodeyInlineSpansButKeepsSurroundingProse() {
        val result = prepareSpeech(
            "Avoid `aVeryLongIdentifierNameThatExceedsFortyCharacters` and `foo(x) = { y }`."
        )
        assertFalse(result.contains("aVeryLongIdentifierNameThatExceedsFortyCharacters"))
        assertFalse(result.contains("foo(x)"))
        assertFalse(result.contains("`"))
        assertFalse(result.contains("{"))

        assertEquals(
            "I updated and all tests passed.",
            prepareSpeech("I updated `runTests()` and all tests passed."),
        )
        val longUrl = "https://example.com/" + "a".repeat(3_000)
        assertEquals(
            "Read the guide now.",
            prepareSpeech("Read [the guide]($longUrl) now."),
        )
    }

    @Test
    fun handlesRepeatedSegmentsAndLongUnbrokenInputSafely() {
        assertEquals("", prepareSpeech("a.".repeat(16_000)))
        assertEquals("", prepareSpeech("a".repeat(32_000)))
        val longWords = prepareSpeech("word ".repeat(8_000))
        assertEquals("word ".repeat(7_999) + "word", longWords)
    }

    @Test
    fun dropsFencedCodeIncludingUnterminatedFences() {
        val closed = prepareSpeech("Before\n```kotlin\nval secret = 1\n```\nAfter")
        assertTrue(closed.contains("Before"))
        assertTrue(closed.contains("After"))
        assertFalse(closed.contains("secret"))
        assertFalse(closed.contains("```"))

        val unterminated = prepareSpeech("Before\n~~~json\n{\"secret\":\"value\"}")
        assertTrue(unterminated.contains("Before"))
        assertFalse(unterminated.contains("secret"))
        assertFalse(unterminated.contains("value"))
        assertFalse(unterminated.contains("~~~"))
    }

    @Test
    fun dropsMarkdownAndHtmlTables() {
        val markdown = prepareSpeech(
            "Before\n| Name | Secret |\n|---|---|\n| Alice | hunter2 |\nAfter"
        )
        assertTrue(markdown.contains("Before"))
        assertTrue(markdown.contains("After"))
        assertFalse(markdown.contains("Alice"))
        assertFalse(markdown.contains("hunter2"))
        assertFalse(markdown.contains("|"))

        val html = prepareSpeech("Before\n<table><tr><td>cell secret</td></tr></table>\nAfter")
        assertTrue(html.contains("Before"))
        assertTrue(html.contains("After"))
        assertFalse(html.contains("cell secret"))
    }

    @Test
    fun dropsUrlsModelTokensAndHiddenThinkTags() {
        assertEquals("Visit now.", prepareSpeech("Visit https://example.com/a?token=abc now."))
        assertEquals("", prepareSpeech("https://example.com"))

        val tokens = prepareSpeech("Hello <|endoftext|> [INST] world <s> [CLS]")
        assertTrue(tokens.contains("Hello"))
        assertTrue(tokens.contains("world"))
        assertFalse(tokens.contains("<|"))
        assertFalse(tokens.contains("INST"))
        assertFalse(tokens.contains("CLS"))
        assertFalse(tokens.contains("<s>"))

        val open = "<" + "think" + ">"
        val close = "<" + "/" + "think" + ">"
        val think = prepareSpeech("Visible " + open + "hidden chain of thought" + close + " answer")
        assertTrue(think.contains("Visible"))
        assertTrue(think.contains("answer"))
        assertFalse(think.contains("hidden chain"))
        assertFalse(think.contains("think"))

        val unterminated = prepareSpeech("Hello\n" + open + "unfinished secret reasoning")
        assertEquals("Hello", unterminated)
    }

    @Test
    fun dropsStructuredShellAndTechnicalOutput() {
        val json = prepareSpeech("Before\n{\"ok\": true, \"items\": [1, 2]}\nAfter")
        assertTrue(json.contains("Before"))
        assertTrue(json.contains("After"))
        assertFalse(json.contains("items"))

        val shell = prepareSpeech("Before\n$ ls -la\nAfter")
        assertTrue(shell.contains("Before"))
        assertTrue(shell.contains("After"))
        assertFalse(shell.contains("ls -la"))

        val technical = prepareSpeech(
            "Before\n" +
                "2026-12-24 10:00:00 INFO started\n" +
                "Traceback (most recent call last):\n" +
                "  File \"x.py\", line 1\n" +
                "ValueError: bad\n" +
                "val x = 1\n" +
                "After"
        )
        assertTrue(technical.contains("Before"))
        assertTrue(technical.contains("After"))
        assertFalse(technical.contains("INFO"))
        assertFalse(technical.contains("Traceback"))
        assertFalse(technical.contains("ValueError"))
        assertFalse(technical.contains("val x"))
    }

    @Test
    fun dropsCredentialMarkersAndAuthorizationMaterial() {
        val result = prepareSpeech(
            "Authorization: Bearer abc123\n" +
                "Authorization: Basic dXNlcjpwYXNz\n" +
                "password=hunter2\n" +
                "api_key: abcdef123456\n" +
                "sk-test-1234567890\n" +
                "My password is Swordfish.\n" +
                "token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijk"
        )
        assertFalse(result.contains("abc123"))
        assertFalse(result.contains("dXNlcjpwYXNz"))
        assertFalse(result.contains("hunter2"))
        assertFalse(result.contains("abcdef123456"))
        assertFalse(result.contains("Swordfish"))
        assertFalse(result.contains("sk-test"))
        assertFalse(result.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(result.contains("Bearer"))

        val pem = prepareSpeech(
            "Before\n-----BEGIN PRIVATE KEY-----\nMIIEsecret\n-----END PRIVATE KEY-----\nAfter"
        )
        assertTrue(pem.contains("Before"))
        assertTrue(pem.contains("After"))
        assertFalse(pem.contains("MIIE"))

        val discussion = prepareSpeech("The password is required.")
        assertEquals("The password is required.", discussion)
    }

    @Test
    fun dropsQuotedSecretAssignmentsAndSpokenSecretsIncludingTruncatedAndEscapedValues() {
        val secret = "Synthetic placeholder. Not"
        val bad = listOf("Synthetic", "placeholder", "quoted", "Not")
        fun check(label: String, text: String, prose: String) {
            assertTrue("$label prose", text.contains(prose))
            assertFalse("$label leaked", bad.any { text.contains(it) })
        }
        for (marker in secretMarkers) for (quote in listOf('"', '\'')) {
            val escaped = "Synthetic \\${quote}quoted\\${quote} placeholder"
            check("complete", prepareSpeech("$marker$quote$secret$quote then continue."), "then continue.")
            check("escaped", prepareSpeech("$marker$quote$escaped$quote then continue."), "then continue.")
            check("truncated", prepareSpeech("$marker$quote$secret\nNext line."), "Next line.")
            check("escaped truncated", prepareSpeech("$marker$quote$escaped\nNext line."), "Next line.")
        }
    }

    @Test
    fun quotedSecretPrefixesDoNotLeakAfterOpeningQuote() {
        val bad = listOf("Synthetic", "placeholder", "Not")
        for (marker in secretMarkers) for (quote in listOf('"', '\'')) {
            val full = "${marker}${quote}Synthetic placeholder. Not${quote} Then continue."
            assertTrue(prepareSpeech(full).contains("Then continue."))
            for (end in marker.length + 1..full.length) {
                val result = prepareSpeech(full.substring(0, end))
                assertFalse("prefix $end leaked", bad.any { result.contains(it) })
            }
        }
    }

    @Test
    fun dropsSpokenMultiWordCredentialsAndKeepsSafeOrKnownTokenProse() {
        assertEquals("The password is required.", prepareSpeech("The password is required."))
        assertEquals("The password is \"required\".", prepareSpeech("The password is \"required\"."))
        for (quote in listOf('"', '\'')) {
            val result = prepareSpeech("My password is ${quote}blue fox${quote} and more.")
            assertTrue(result.contains("and more."))
            assertFalse(result.contains("blue") || result.contains("fox"))
        }
        val known = prepareSpeech(
            "Visible. api_key=\"sk-test-1234567890\" then continue.\n" +
                "Also password=\"prefix sk-test-1234567890 suffix\" and finish.\n" +
                "My password is \"sk-test-1234567890 suffix\" and proceed.\n" +
                "Visible. api_key=sk-test-1234567890 then continue."
        )
        assertTrue(known.contains("then continue."))
        assertTrue(known.contains("and finish."))
        assertTrue(known.contains("and proceed."))
        assertFalse(known.contains("sk-test") || known.contains("1234567890") || known.contains("prefix") || known.contains("suffix"))
    }

    @Test
    fun retainsNaturalProseDespiteTechnicalLookingWords() {
        val text = "Python is fun.\n" +
            "Go to the store.\n" +
            "Make sure to call me.\n" +
            "Return the book.\n" +
            "Select the best option from the list."
        val result = prepareSpeech(text)
        assertTrue(result.contains("Python is fun."))
        assertTrue(result.contains("Go to the store."))
        assertTrue(result.contains("Make sure to call me."))
        assertTrue(result.contains("Return the book."))
        assertTrue(result.contains("Select the best option from the list."))
    }

    @Test
    fun nothingSafeProducesEmptyOutput() {
        assertEquals("", prepareSpeech(""))
        assertEquals("", prepareSpeech("   \n\t "))
        assertEquals("", prepareSpeech("```\nrm -rf /\n```"))
        assertEquals("", prepareSpeech("😀"))
    }

    @Test
    fun retainsFullSpeechWithoutOldLengthCutoff() {
        val sentences = prepareSpeech("This is a sentence. ".repeat(200))
        assertEquals("This is a sentence. ".repeat(199) + "This is a sentence.", sentences)
        assertTrue(sentences.endsWith("."))

        val words = prepareSpeech("word ".repeat(400))
        assertEquals("word ".repeat(399) + "word", words)
        assertFalse(words.endsWith("\u2026"))

        val huge = prepareSpeech("Hello. " + "word ".repeat(20_000))
        assertEquals("Hello. " + "word ".repeat(19_999) + "word", huge)
        assertTrue(huge.startsWith("Hello."))
    }

    @Test
    fun retainsLongWordsRepeatedWordsGreekAndEmojiProse() {
        val longWord = "pneumonoultramicroscopicsilicovolcanoconiosis" +
            "antidisestablishmentarianism" +
            "supercalifragilisticexpialidocious"
        assertTrue(longWord.length > 80)
        assertEquals(longWord, prepareSpeech(longWord))
        assertEquals("Say $longWord now.", prepareSpeech("Say $longWord now."))
        assertEquals("Say $longWord.", prepareSpeech("Say $longWord."))
        assertEquals("Say ($longWord)!", prepareSpeech("Say ($longWord)!"))

        val longGreek = "καλημέρα".repeat(15)
        assertEquals("Λέμε $longGreek τέλος.", prepareSpeech("Λέμε $longGreek τέλος."))

        val repeatedWord = "word".repeat(1_250)
        assertEquals(repeatedWord, prepareSpeech(repeatedWord))
        val repeatedGreek = "αβγ".repeat(1_500)
        assertEquals("Here $repeatedGreek end.", prepareSpeech("Here $repeatedGreek end."))
        val greekEmoji = "καλημέρα😀".repeat(100)
        assertEquals("Unicode $greekEmoji end.", prepareSpeech("Unicode $greekEmoji end."))
    }

    @Test
    fun dropsOpaqueTechnicalRunsButKeepsSurroundingProse() {
        val base64 = "QWxhZGRpbjpvcGVuIHNlc2FtZQ==".repeat(200)
        assertTrue(base64.length > 80)
        assertEquals("", prepareSpeech(base64))
        assertEquals("Remove this now.", prepareSpeech("Remove $base64 this now."))

        val hexBlob = "0123456789abcdef".repeat(100)
        assertEquals("", prepareSpeech(hexBlob))
        assertEquals("Keep this.", prepareSpeech("Keep $hexBlob this."))
    }

    @Test
    fun retainsWholeInputBeyondOldLimitAndDropsLateFence() {
        val filler = "word ".repeat(7_000)
        val text = "Start. " + filler + " End."
        val result = prepareSpeech(text)
        assertEquals("Start. " + "word ".repeat(6_999) + "word End.", result)

        val fenceBody = "val secret = 1\n".repeat(2_500)
        assertTrue(fenceBody.length > 32_768)
        val fenced = prepareSpeech("Before.\n```kotlin\n" + fenceBody + "```\nAfter.")
        assertEquals("Before.\nAfter.", fenced)
        assertFalse(fenced.contains("secret"))
        assertFalse(fenced.contains("```"))
    }

    @Test
    fun keepsNumberedItemsAndParagraphsInOrder() {
        val items = (1..12).joinToString("\n") { i -> "$i. Item number $i has a short sentence." }
        val expectedItems = (1..12).joinToString("\n") { i -> "Item number $i has a short sentence." }
        assertEquals(expectedItems, prepareSpeech(items))

        val paragraphs = prepareSpeech(
            "First paragraph one.\n\nSecond paragraph two.\n\nThird paragraph three."
        )
        assertEquals(
            "First paragraph one.\nSecond paragraph two.\nThird paragraph three.",
            paragraphs,
        )
    }

    @Test
    fun retainsTextBelowAtAndAboveOldSpeechLimit() {
        val below = (1..240).joinToString(" ") { "word" }
        assertEquals(1_199, below.length)
        assertEquals(below, prepareSpeech(below))

        val exact = "word ".repeat(239) + "wordx"
        assertEquals(1_200, exact.length)
        assertEquals(exact, prepareSpeech(exact))

        val over = "word ".repeat(240) + "extra"
        assertTrue(over.length > 1_200)
        assertEquals(over, prepareSpeech(over))

        val fiveK = "word ".repeat(999) + "word."
        assertEquals(5_000, fiveK.length)
        assertEquals(fiveK, prepareSpeech(fiveK))

        val twentyK = "word ".repeat(3_999) + "word."
        assertEquals(20_000, twentyK.length)
        assertEquals(twentyK, prepareSpeech(twentyK))
    }

    @Test
    fun retainsMixedEnglishAndGreekPunctuationAndProse() {
        val text = "First sentence. Δεύτερη πρόταση\u037E Τρίτη\u0387 Final question?"
        assertEquals(text, prepareSpeech(text))
    }
}
