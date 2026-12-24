package com.smithofbits.voxsmith.speech

import androidx.test.ext.junit.runners.AndroidJUnit4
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
}
