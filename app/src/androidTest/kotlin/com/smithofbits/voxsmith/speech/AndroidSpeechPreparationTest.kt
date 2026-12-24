package com.smithofbits.voxsmith.speech

import android.speech.tts.TextToSpeech
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smithofbits.voxsmith.voice.VoicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidSpeechPreparationTest {
    @Test
    fun preparesEnglishAndGreekMarkdownOnDevice() {
        val en = prepareSpeech("# Summary\n\nSee [docs](https://example.com).\n```kotlin\nval secret = 1\n```")
        assertTrue(en.contains("Summary"))
        assertTrue(en.contains("docs"))
        assertFalse(en.contains("https://"))
        assertFalse(en.contains("secret"))
        assertFalse(en.contains("```"))

        val el = prepareSpeech("## Σύνοψη\n\nΔείτε [την τεκμηρίωση](https://example.gr/docs).\n```sh\nrm -rf /\n```")
        assertTrue(el.contains("Σύνοψη"))
        assertTrue(el.contains("την τεκμηρίωση"))
        assertFalse(el.contains("https://"))
        assertFalse(el.contains("rm -rf"))
        assertFalse(el.contains("```"))
    }

    @Test
    fun chunksFullPreparedAndroidReplyPastRawAndTtsLimits() {
        val sentenceEn = "Voxsmith reads Android replies aloud with punctuation, clarity, and care."
        val sentenceEl =
            "Η εφαρμογή διαβάζει τις απαντήσεις του Android δυνατά — με σαφήνεια, στίξη και προσοχή;"
        val raw = buildString {
            append("Αρχή Android.").append('\n')
            repeat(280) {
                append(sentenceEn).append('\n')
                append(sentenceEl).append('\n')
            }
            append("Τέλος Android — διατηρήθηκε!")
        }
        val prepared = prepareSpeech(raw)
        assertEquals("Prepared speech should keep the full normalized input", raw, prepared)
        val ttsLimit = TextToSpeech.getMaxSpeechInputLength()
        assertTrue("TTS input limit should be positive", ttsLimit > 0)
        assertTrue("Reply should exceed the 32,768 raw limit", raw.length > 32_768)
        assertTrue("Reply should exceed the TTS input limit", raw.length > ttsLimit)
        val chunks = speechChunks(prepared, ttsLimit).toList()
        assertTrue("Prepared reply should need multiple chunks", chunks.size > 1)
        assertTrue(
            "Every chunk should be non-blank and within the TTS limit",
            chunks.all { it.isNotBlank() && it.length <= ttsLimit },
        )
        assertEquals("Chunks should concatenate exactly", prepared, chunks.joinToString(""))
    }

    @Test
    fun chunksLongMixedTokenWithoutSplittingEmojiFamilies() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
        val token = "αβγ" + family.repeat(150) + "end"
        val maxChars = VoicePolicy.MAX_SPEECH_CHUNK_CHARS
        val prepared = prepareSpeech(token)
        assertEquals("Prepared token should be unchanged", token, prepared)
        val chunks = speechChunks(prepared, maxChars).toList()
        assertEquals("Chunks should rejoin the full token", prepared, chunks.joinToString(""))
        assertTrue(
            "Chunks should be non-blank and within the app ceiling",
            chunks.all { it.isNotBlank() && it.length <= maxChars },
        )
        for ((index, chunk) in chunks.withIndex()) {
            assertFalse("Chunk must not start with a low surrogate", chunk.first() in '\uDC00'..'\uDFFF')
            assertFalse("Chunk must not end with a high surrogate", chunk.last() in '\uD800'..'\uDBFF')
            var body = chunk
            if (index == 0) {
                assertTrue("Prefix should stay in the first chunk", body.startsWith("αβγ"))
                body = body.removePrefix("αβγ")
            }
            if (index == chunks.lastIndex) {
                assertTrue("Suffix should stay in the last chunk", body.endsWith("end"))
                body = body.removeSuffix("end")
            }
            assertEquals(
                "Chunk should contain only whole emoji families",
                family.repeat(body.length / family.length),
                body,
            )
        }
    }
}
