package com.smithofbits.voxsmith.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferedAudioPolicyTest {
    private fun voicedPcm(
        preRollMs: Int = 200,
        voicedMs: Int = 500,
        trailingMs: Int = 900,
        amplitude: Short = 8_000,
    ): ShortArray {
        val pre = preRollMs * BufferedAudioPolicy.SAMPLE_RATE / 1_000
        val voiced = voicedMs * BufferedAudioPolicy.SAMPLE_RATE / 1_000
        val trailing = trailingMs * BufferedAudioPolicy.SAMPLE_RATE / 1_000
        val samples = ShortArray(pre + voiced + trailing)
        for (i in pre until pre + voiced) {
            samples[i] = if (((i - pre) / 16) % 2 == 0) amplitude else (-amplitude).toShort()
        }
        return samples
    }

    @Test
    fun planRejectsOutOfBoundsAndOverThirtySeconds() {
        val pcm = ShortArray(100) { 1_000.toShort() }
        assertThrows(IllegalArgumentException::class.java) {
            BufferedAudioPolicy.plan(pcm, -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BufferedAudioPolicy.plan(pcm, pcm.size + 1)
        }
        val tooLong = ShortArray(BufferedAudioPolicy.MAX_INPUT_SAMPLES + 1)
        assertThrows(IllegalArgumentException::class.java) {
            BufferedAudioPolicy.plan(tooLong, tooLong.size)
        }
    }

    @Test
    fun planRequiresMeaningfulVoicedContent() {
        assertNull(BufferedAudioPolicy.plan(ShortArray(1_000), 0))
        assertNull(BufferedAudioPolicy.plan(ShortArray(1_000), 1_000))
        assertNull(BufferedAudioPolicy.plan(ShortArray(1_000) { 20.toShort() }, 1_000))
        val tinyVoiced = ShortArray(2_000)
        for (i in 0 until 20) tinyVoiced[i] = 5_000.toShort()
        assertNull(BufferedAudioPolicy.plan(tinyVoiced, tinyVoiced.size))
    }

    @Test
    fun planUsesLastVoicedSampleAndPadsTrailingSilenceWithinThirtySeconds() {
        val withTrailing = voicedPcm(preRollMs = 200, voicedMs = 500, trailingMs = 1_300)
        val plan = BufferedAudioPolicy.plan(withTrailing, withTrailing.size)
        assertNotNull(plan)
        val expectedLastVoiced = (200 + 500) * BufferedAudioPolicy.SAMPLE_RATE / 1_000 - 1
        assertEquals(expectedLastVoiced, plan!!.lastVoicedSample)
        assertEquals(expectedLastVoiced + 1, plan.voicedPayloadBytes / BufferedAudioPolicy.BYTES_PER_SAMPLE)
        assertEquals(withTrailing.size, plan.writtenSamples)
        assertEquals(withTrailing.size * BufferedAudioPolicy.BYTES_PER_SAMPLE, plan.writtenBytes)

        val shortTrailing = voicedPcm(preRollMs = 100, voicedMs = 500, trailingMs = 0)
        val padded = BufferedAudioPolicy.plan(shortTrailing, shortTrailing.size)
        assertNotNull(padded)
        assertEquals(
            padded!!.lastVoicedSample + 1 + BufferedAudioPolicy.TARGET_TRAILING_SILENCE_SAMPLES,
            padded.writtenSamples,
        )
        assertTrue(padded.writtenSamples > shortTrailing.size)
        val trailingSamples = padded.writtenSamples - (padded.lastVoicedSample + 1)
        assertEquals(BufferedAudioPolicy.TARGET_TRAILING_SILENCE_SAMPLES, trailingSamples)

        val nearLimit = ShortArray(BufferedAudioPolicy.MAX_INPUT_SAMPLES)
        nearLimit[BufferedAudioPolicy.MAX_INPUT_SAMPLES - 1] = 10_000.toShort()
        for (i in 0 until 100) {
            nearLimit[BufferedAudioPolicy.MAX_INPUT_SAMPLES - 101 + i] = 10_000.toShort()
        }
        val capped = BufferedAudioPolicy.plan(nearLimit, nearLimit.size)
        assertNotNull(capped)
        assertEquals(BufferedAudioPolicy.MAX_INPUT_SAMPLES, capped!!.writtenSamples)
    }

    @Test
    fun evidenceRequiresAllVoicedBytesMinEvidenceAndAllowsTrailingUnread() {
        val pcm = voicedPcm(preRollMs = 200, voicedMs = 500, trailingMs = 1_300)
        val plan = requireNotNull(BufferedAudioPolicy.plan(pcm, pcm.size))
        val totalBytes = plan.writtenBytes
        val required = BufferedAudioPolicy.requiredReadBytes(totalBytes, plan)
        assertEquals(
            maxOf(
                BufferedAudioPolicy.MIN_EVIDENCE_BYTES,
                plan.voicedPayloadBytes,
                totalBytes - BufferedAudioPolicy.TRAILING_SILENCE_ALLOWANCE_BYTES,
            ),
            required,
        )

        assertTrue(BufferedAudioPolicy.isVerifiedRead(totalBytes, 0, plan))
        assertTrue(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes - required, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes - required + 1, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes - 10_000, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, null, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(null as PipeSnapshot?, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, -1, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes + 1, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(0, 0, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(plan.voicedPayloadBytes - 1, 0, plan))
    }

    @Test
    fun evidenceUsesMeaningfulMinimumForShortVoicedPayload() {
        val shortVoiced = ShortArray(1_000) { 5_000.toShort() }
        val plan = requireNotNull(BufferedAudioPolicy.plan(shortVoiced, shortVoiced.size))
        val totalBytes = plan.writtenBytes
        val required = BufferedAudioPolicy.requiredReadBytes(totalBytes, plan)
        assertEquals(BufferedAudioPolicy.MIN_EVIDENCE_BYTES, required)
        assertTrue(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes - required, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes - required + 1, plan))
        assertFalse(BufferedAudioPolicy.isVerifiedRead(totalBytes, totalBytes - (required - 1), plan))
    }

    @Test
    fun terminalTimeoutUsesInputDurationPlusGraceCappedAtMax() {
        assertEquals(7_000L, BufferedAudioPolicy.terminalTimeoutMs(32_000, 5_000L, 35_000L))
        assertEquals(35_000L, BufferedAudioPolicy.terminalTimeoutMs(480_000, 5_000L, 35_000L))
        assertEquals(35_000L, BufferedAudioPolicy.terminalTimeoutMs(480_000, 10_000L, 35_000L))
        assertEquals(500L, BufferedAudioPolicy.terminalTimeoutMs(0, 500L, 35_000L))
    }

    @Test
    fun timingMustBePositiveAndBounded() {
        assertThrows(IllegalArgumentException::class.java) {
            BufferedRecognitionTiming(writerStallMs = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BufferedRecognitionTiming(terminalGraceMs = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BufferedRecognitionTiming(chunkBytes = 1)
        }
        assertEquals(35_000L, BufferedRecognitionTiming.DEFAULT.maxTerminalTimeoutMs)
        assertEquals(5_000L, BufferedRecognitionTiming.DEFAULT.terminalGraceMs)
    }
}
