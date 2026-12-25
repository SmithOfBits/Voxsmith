package com.smithofbits.voxsmith.speech

import java.util.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingSpeechTest {
    private data class Scenario(val name: String, val raw: String, val forbidden: List<String> = emptyList())
    private fun assertStreaming(scenario: Scenario, ends: List<Int>): List<String> {
        val final = prepareSpeech(scenario.raw)
        for (bad in scenario.forbidden) assertFalse("${scenario.name} final leaked forbidden token", final.contains(bad))
        var committed = ""
        val extensions = ArrayList<String>()
        for (end in ends) {
            if (end !in 1 until scenario.raw.length) continue
            val candidate = stableSpeechPrefix(scenario.raw.substring(0, end))
            val label = "${scenario.name} at $end"
            assertWellFormed(candidate, label)
            assertFalse("$label dangling ZWJ", candidate.endsWith("\u200D"))
            assertTrue("$label must prefix final", final.startsWith(candidate))
            if (candidate.isNotEmpty()) assertTrue("$label without speech", candidate.any { it.isLetterOrDigit() })
            for (bad in scenario.forbidden) assertFalse("$label leaked forbidden token", candidate.contains(bad))
            if (candidate.length > committed.length) {
                assertTrue("$label must extend committed", candidate.startsWith(committed))
                extensions += candidate.removePrefix(committed)
                committed = candidate
            } else {
                assertTrue("$label must not retract", committed.startsWith(candidate))
            }
        }
        assertTrue("${scenario.name} committed must prefix final", final.startsWith(committed))
        return extensions
    }
    private fun assertWellFormed(text: String, label: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                assertTrue("$label bad high surrogate", i + 1 < text.length && text[i + 1].isLowSurrogate())
                i += 2
            } else {
                assertFalse("$label unpaired low surrogate", c.isLowSurrogate())
                i++
            }
        }
    }
    private fun randomEnds(raw: String, seed: Long, min: Int = 1, max: Int = 7): List<Int> {
        val random = Random(seed)
        val ends = ArrayList<Int>()
        var i = 0
        while (i < raw.length) {
            i = minOf(raw.length, i + min + random.nextInt(max - min + 1))
            if (i < raw.length) ends += i
        }
        return ends
    }
    private fun regexEnds(raw: String, regex: Regex): List<Int> =
        regex.findAll(raw).map { it.range.last + 1 }.filter { it in 1 until raw.length }.toList()
    private fun tokenEnds(raw: String) = regexEnds(raw, Regex("""\s*\S+\s*"""))
    private fun sentenceEnds(raw: String) = regexEnds(raw, Regex("""[.!?;…\u037E\u0387]["')\]}»›”’]*\s+"""))
    private fun everyOtherSentence(raw: String) = sentenceEnds(raw).filterIndexed { i, _ -> i % 2 == 1 }
    private fun punctuationEnds(raw: String): List<Int> = sortedSetOf<Int>().apply {
        Regex("""[.,!?;:…\u037E\u0387()\[\]{}"'`*_~#-]""").findAll(raw).forEach { m ->
            if (m.range.first in 1 until raw.length) add(m.range.first)
            if (m.range.last + 1 in 1 until raw.length) add(m.range.last + 1)
        }
    }.toList()
    private fun scenarios(): List<Scenario> = listOf(
        Scenario(
            "englishProse",
            "The harbor wakes early. A ferry sounds its horn across the water. Children carry folded notes along " +
                "the stone wall. By noon the market fills with music and fresh bread. The baker waves from the door " +
                "while gulls circle above. Travelers compare maps near the fountain. Shopkeepers stack baskets of " +
                "fruit and cheese. Everyone waits for the morning light to return across the hills. Neighbors trade " +
                "stories about the storm. The missing boat returns before sunset.",
        ),
        Scenario(
            "greekProse",
            "Το λιμάνι ξυπνά νωρίς. Το πλοίο σφυρίζει δυνατά πάνω από το νερό. Τα παιδιά κρατούν σημειώσεις " +
                "στον πέτρινο τοίχο. Το μεσημέρι η αγορά γεμίζει μουσική και φρέσκο ψωμί\u0387 Ο φούρναρης " +
                "χαιρετά από την πόρτα ενώ οι γλάροι πετούν ψηλά. Οι ταξιδιώτες κοιτάζουν χάρτες κοντά στο " +
                "σιντριβάνι. Οι έμποροι στοιβάζουν καλάθια με φρούτα και τυρί. Όλοι περιμένουν το φως του " +
                "πρωινού να επιστρέψει\u037E Οι γείτονες λένε ιστορίες για την καταιγίδα; Το χαμένο πλοίο " +
                "γυρίζει πριν τη δύση.",
        ),
        Scenario("singleToken", "Hello."),
        Scenario("severalSentences", "Alpha one. Beta two! Gamma three? Delta four; Epsilon five."),
        Scenario("mixedGreekPunctuation", "Good morning, friend. Καλημέρα φίλε μου. How are you today? Τι κάνεις σήμερα\u037E Όλα καλά\u0387 ευχαριστώ;"),
        Scenario(
            "noPunctuation",
            "the quiet harbor wakes before sunrise while gulls circle above cold water and a baker carries warm " +
                "bread past the stone wall toward the market square where neighbors trade stories about the storm " +
                "and the missing boat from last winter and wait a little longer for the final signal",
        ),
        Scenario("numbersAndTimes", "Dr. Smith arrived on 2026-12-25 at 10:30 with version v2.6.7 and paid 3.14 dollars. Δείτε π.χ. το αρχείο. Next appointment is at 09:05 on 2027-01-03."),
        Scenario(
            "urls",
            "Visit https://voxsmith.example/secret-path?token=topsecret42 now. See www.example.org/docs and " +
                "example.net/path, ftp://files.example.org/pub, wss://socket.example/ws, and " +
                "mailto:support@example.com for details. Done.",
            listOf("http", "ftp", "wss", "mailto", "www.", "example", "voxsmith", "secret", "topsecret", "token", "files", "socket", "support", "://"),
        ),
        Scenario(
            "listsAndBullets",
            "Things to remember:\n- First item is ready\n- Second item is ready\n* Third starred item\n" +
                "+ Fourth plus item\n1. First numbered item\n2) Second numbered item\n12. Twelfth numbered item\nAfter the list.",
            listOf("- ", "* ", "+ ", "1.", "2)", "12."),
        ),
        Scenario(
            "inlineMarkdown",
            "Read [the guide](https://voxsmith.example/guide), `shortTerm`, and *remember* this.\n## Heading with **bold** words.",
            listOf("[", "](", "http", "voxsmith", "`", "*", "##"),
        ),
        Scenario(
            "codeAndFences",
            "Run `rm -rf /tmp/secret-key` and wait.\nBefore.\n```kotlin\nval secret = \"hunter2\"\n" +
                "println(secret)\n```\nAfter.\nVisible start.\n~~~text\nhidden line with token abc123",
            listOf("`", "rm", "/tmp", "secret", "hunter2", "```", "kotlin", "println", "val ", "~~~", "hidden", "token", "abc123"),
        ),
        Scenario(
            "secretsAndCredentials",
            "Here is the header.\nAuthorization: Bearer abc123\napi_key=sk-live-9876543210\n" +
                "My password is \"Swordfish42\" and done.\nAfter everything.",
            listOf("Auth", "Bear", "abc", "api", "sk-", "9876", "pass", "Sword", "hunter"),
        ),
        Scenario(
            "thinkBlock",
            "Visible opening. <think>hidden chain of thought with password=swordfish123</think> Final answer.\n" +
                "Visible start.\n<thinking>unfinished hidden reasoning",
            listOf("<", "think", "hidden", "chain", "password", "swordfish", "reasoning", "unfinished"),
        ),
        Scenario(
            "unicodeAndEmoji",
            "\uD83D\uDE00\nHello \uD83D\uDE00 world! Family " +
                "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66 arrives. Greek καλημέρα and cafe\u0301.",
        ),
        Scenario("whitespace", "  First   line.\n\n\tSecond line with  extra   spaces.  "),
    )
    @Test
    fun scenariosMatchPrepareSpeechAcrossBoundaryModes() {
        scenarios().forEachIndexed { index, scenario ->
            val raw = scenario.raw
            if (raw.length <= 500) assertStreaming(scenario, (1 until raw.length).toList())
            assertStreaming(scenario, tokenEnds(raw))
            assertStreaming(scenario, sentenceEnds(raw))
            assertStreaming(scenario, everyOtherSentence(raw))
            assertStreaming(scenario, punctuationEnds(raw))
            assertStreaming(scenario, randomEnds(raw, 0x5EEDL + index * 31L))
        }
    }
    @Test
    fun englishAndGreekProseMakeEarlyProgress() {
        val first = mapOf("englishProse" to "The harbor wakes early.", "greekProse" to "Το λιμάνι ξυπνά νωρίς.")
        for (scenario in scenarios().filter { it.name in first }) {
            val final = prepareSpeech(scenario.raw)
            val early = stableSpeechPrefix(scenario.raw.substring(0, scenario.raw.length * 2 / 3))
            assertWellFormed(early, scenario.name)
            assertTrue("${scenario.name} early content", early.startsWith(first.getValue(scenario.name)))
            assertTrue("${scenario.name} early safe", final.startsWith(early))
            assertTrue("${scenario.name} sentence extensions", assertStreaming(scenario, sentenceEnds(scenario.raw)).size >= 2)
        }
    }
    @Test
    fun noCutsAfterAbbreviationsOrInsideNumbersAndVersions() {
        val raw = "Dr. Smith arrived on 2026-12-25 at 10:30 with version v2.6.7 and paid 3.14 dollars. " +
            "Δείτε π.χ. το αρχείο. Τέλος."
        val final = prepareSpeech(raw)
        fun check(end: Int, partial: String) {
            val prefix = stableSpeechPrefix(raw.substring(0, end))
            assertTrue("$partial safe", final.startsWith(prefix))
            val trimmed = prefix.trimEnd()
            for (n in 1..partial.length) assertFalse("cut inside $partial", trimmed.endsWith(partial.take(n)))
        }
        check(raw.indexOf("Dr.") + 3, "Dr.")
        check(raw.indexOf("Dr. ") + 4, "Dr.")
        check(raw.indexOf("π.χ.") + 4, "π.χ.")
        check(raw.indexOf("π.χ. ") + 5, "π.χ.")
        check(raw.indexOf("3.14") + 2, "3.")
        check(raw.indexOf("3.14") + 3, "3.1")
        check(raw.indexOf("v2.6.7") + 3, "v2.")
        check(raw.indexOf("v2.6.7") + 4, "v2.6")
        check(raw.indexOf("v2.6.7") + 5, "v2.6.")
    }
    @Test
    fun longUnpunctuatedProseMakesRepeatedProgress() {
        val raw = "Start here " + "word ".repeat(1_000) + "end."
        assertTrue(raw.length > 5_000)
        val final = prepareSpeech(raw)
        val early = stableSpeechPrefix(raw.substring(0, 270))
        assertWellFormed(early, "long early")
        assertTrue("early speech", early.length >= 32 && early.any { it.isLetterOrDigit() })
        assertTrue("early safe", final.startsWith(early))
        val extensions = assertStreaming(Scenario("longUnpunctuated", raw), randomEnds(raw, 42L, 220, 380))
        assertTrue("repeated progress", extensions.size >= 3)
        assertTrue("useful progress", extensions.sumOf { it.length } >= 500)
    }
    @Test
    fun partialHiddenContentNeverEntersNonfinalSpeech() {
        val cases = listOf(
            Triple("Visit https://voxsmith.example/secret", "Visit now.", listOf("http", "voxsmith", "example", "secret", "://")),
            Triple("Read [the guide](https://voxsmith.example/gu", "Read the guide now.", listOf("[", "](", "http", "voxsmith", "example")),
            Triple("Run `rm -rf /tmp/secret", "Run and wait.", listOf("`", "rm", "/tmp", "secret")),
            Triple("Before\n```kotlin\nval secret = 42", "Before\nAfter.", listOf("```", "kotlin", "val ", "secret")),
            Triple("Visible <think>hidden reasoning", "Visible answer.", listOf("<", "think", "hidden")),
            Triple("Header\nAuthorization: Bearer abc123", "Header\nAfter.", listOf("Auth", "Bear", "abc123")),
            Triple("Header\napi_key=sk-live-9876543210", "Header\nAfter.", listOf("api", "sk-", "9876")),
            Triple("Header\npassword=\"Swordfish", "Header\nAfter.", listOf("pass", "Sword")),
        )
        cases.forEachIndexed { i, (snapshot, final, forbidden) ->
            val prefix = stableSpeechPrefix(snapshot)
            assertWellFormed(prefix, "partial $i")
            assertTrue("partial $i safe", final.startsWith(prefix))
            for (bad in forbidden) assertFalse("partial $i leaked forbidden token", prefix.contains(bad))
        }
    }
    @Test
    fun emptyAndAmbiguousSnapshotsReturnNoSpeech() {
        val inputs = listOf(
            "", "   \n\t ", "\uD83D\uDE00", "https", "https://voxsmith.example/secret", "www.example.org/docs",
            "```kotlin\nval secret = 42", "~~~text\nhidden token abc123", "<think>hidden reasoning",
            "<thinking>unfinished hidden reasoning", "Authorization: Bearer abc123",
            "api_key=sk-live-9876543210", "password=\"Swordfish42\"", "<!-- hidden comment",
            "{\"secret\":\"value\"}", "-----BEGIN PRIVATE KEY-----\nMIIEsecret",
        )
        inputs.forEachIndexed { i, input -> assertTrue("ambiguous $i", stableSpeechPrefix(input).isEmpty()) }
    }
    @Test
    fun seededMixedCorpusRepliesStayPrefixSafe() {
        for (seed in 1..32) {
            val random = Random(seed * 7919L)
            val fence = "fenceSynthetic$seed"
            val think = "reasonSynthetic$seed"
            val shell = "shellSynthetic$seed"
            val json = "jsonSynthetic$seed"
            val secret = "synthetic lantern phrase $seed"
            val table = "tableSynthetic$seed"
            val tag = if (random.nextBoolean()) "think" else "analysis"
            val pieces = listOf(
                "The harbor wakes early near marker $seed; the ferry sounds its horn.\n",
                "Το λιμάνι ξυπνά νωρίς\u0387 το πλοίο περνά\u037E Πάμε τώρα.\n",
                if (random.nextBoolean()) "\n" else "\n\n",
                "- first list entry $seed is ready\n- second list entry $seed is ready\n",
                "```kotlin\nval $fence = $seed\n```\n",
                "Read [the notes](https://example.test/guide?seed=$seed), see www.example.org/$seed, " +
                    "and **remember** this.\n",
                "<$tag>\n$think hidden reasoning\n</$tag>\n",
                "    \$ echo $shell\n    {\"$json\": true}\n",
                "My password is \"$secret\" and done.\n",
                "| Name | Value |\n| --- | --- |\n| row | $table |\n",
            ).shuffled(random)
            val raw = pieces.joinToString("")
            val blockEnds = pieces.runningFold(0) { n, piece -> n + piece.length }.drop(1).filter { it < raw.length }
            val ends = (blockEnds + randomEnds(raw, seed * 104729L, min = 11, max = 47)).distinct().sorted()
            val forbidden = listOf(fence, think, shell, json, secret, table, "https://", "example.test", "www.example.org")
            assertStreaming(Scenario("mixedCorpus-$seed", raw, forbidden), ends)
        }
    }
    @Test
    fun longHyphenLineDoesNotOverflowOrLeak() {
        val raw = "-".repeat(8_000) + "\nHello."
        val prefix = stableSpeechPrefix(raw)
        assertWellFormed(prefix, "longHyphenLine")
        assertTrue("long hyphen line final safe", prepareSpeech(raw).startsWith(prefix))
        assertFalse("long hyphen line leaked technical marker", prefix.contains('-'))
    }
    @Test
    fun partialImageCaptionDoesNotLeakOnSingleCharacterSnapshots() {
        val raw = "Words at the start. ![hidden caption. Hidden. more](https://example.test/) More at the end."
        assertStreaming(
            Scenario("partialImageCaption", raw, listOf("hidden caption")),
            (1 until raw.length).toList(),
        )
    }
    @Test
    fun punctuationFreeCharStreamingMakesBoundedProgress() {
        val raw = "word ".repeat(120)
        assertTrue("fixture length", raw.length == 600)
        val extensions = assertStreaming(
            Scenario("punctuationFreeCharStream", raw),
            (1 until raw.length).toList(),
        )
        assertTrue("expected 2..12 extensions", extensions.size in 2..12)
        assertTrue("extensions must not be tiny word updates", extensions.all { it.length >= 30 })
        val final = prepareSpeech(raw)
        assertTrue("punctuation-free final safe", final.startsWith(extensions.joinToString("")))
    }
}
