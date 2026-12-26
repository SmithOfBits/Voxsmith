package com.smithofbits.voxsmith.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InterruptionBufferTest {
    private fun samples(vararg values: Int): ShortArray =
        ShortArray(values.size) { values[it].toShort() }

    private fun repeated(value: Int, count: Int = INTERRUPTION_FRAME_SAMPLES): ShortArray =
        ShortArray(count) { value.toShort() }

    @Test
    fun preRollIsStrictlyBoundedTo800MsAndKeepsOldestToNewestOrder() {
        val buffer = InterruptionBuffer()
        for (frameIndex in 0..40) {
            buffer.addPreRoll(repeated(frameIndex), echoOnly = false)
        }

        val snapshot = buffer.prerollSnapshot()
        assertEquals(INTERRUPTION_PREROLL_SAMPLES, snapshot.size)
        assertEquals(12_800, snapshot.size)
        assertEquals(40 * INTERRUPTION_FRAME_SAMPLES, snapshot.size)
        for (remainingIndex in 0 until 40) {
            val expectedFrame = remainingIndex + 1
            assertEquals(
                expectedFrame.toShort(),
                snapshot[remainingIndex * INTERRUPTION_FRAME_SAMPLES],
            )
            assertEquals(
                expectedFrame.toShort(),
                snapshot[(remainingIndex + 1) * INTERRUPTION_FRAME_SAMPLES - 1],
            )
        }
    }

    @Test
    fun firstOnsetSampleSurvives700MsThroughBeginCaptureAndWipe() {
        val buffer = InterruptionBuffer()
        repeat(40) {
            buffer.addPreRoll(repeated(-1), echoOnly = false)
        }

        val onset = repeated(7)
        onset[0] = 23_456.toShort()
        buffer.addPreRoll(onset, echoOnly = false)
        val framesSinceOnset = (700 / INTERRUPTION_FRAME_MS).toInt()
        repeat(framesSinceOnset - 1) {
            buffer.addPreRoll(repeated(1), echoOnly = false)
        }

        // Prefilled frames force the ring to wrap; onset plus subsequent frames span 700 ms.
        val onsetOffset =
            INTERRUPTION_PREROLL_SAMPLES - framesSinceOnset * INTERRUPTION_FRAME_SAMPLES
        val snapshot = buffer.prerollSnapshot()
        assertEquals(INTERRUPTION_PREROLL_SAMPLES, snapshot.size)
        assertEquals(23_456.toShort(), snapshot[onsetOffset])

        assertTrue(buffer.beginCapture())
        val capture = requireNotNull(buffer.capturePcm())
        assertEquals(23_456.toShort(), capture[onsetOffset])

        buffer.wipe()
        assertTrue(capture.all { it == 0.toShort() })
        assertEquals(0, buffer.prerollSnapshot().size)
        assertNull(buffer.capturePcm())
    }

    @Test
    fun circularPreRollWrapsInOrderAndEvictsOnlyTheOldestSamples() {
        val buffer = InterruptionBuffer(prerollCapacitySamples = 8, maxCaptureSamples = 64)
        buffer.addPreRoll(samples(1, 2, 3), echoOnly = false)
        buffer.addPreRoll(samples(4, 5, 6), echoOnly = false)
        buffer.addPreRoll(samples(7, 8, 9), echoOnly = false)
        assertArrayEquals(samples(2, 3, 4, 5, 6, 7, 8, 9), buffer.prerollSnapshot())

        buffer.addPreRoll(samples(10, 11, 12), echoOnly = false)
        assertArrayEquals(samples(5, 6, 7, 8, 9, 10, 11, 12), buffer.prerollSnapshot())
    }

    @Test
    fun echoOnlyFramesAdvancePreRollAsSilenceWithoutSplicingOlderSpeech() {
        val buffer = InterruptionBuffer(prerollCapacitySamples = 6, maxCaptureSamples = 64)
        buffer.addPreRoll(samples(1, 2, 3, 4), echoOnly = false)
        assertArrayEquals(samples(1, 2, 3, 4), buffer.prerollSnapshot())

        buffer.addPreRoll(samples(9, 9), echoOnly = true)
        assertArrayEquals(samples(1, 2, 3, 4, 0, 0), buffer.prerollSnapshot())

        // Echo-only time evicts oldest real speech and never inserts echo samples.
        buffer.addPreRoll(samples(8, 8), echoOnly = true)
        assertArrayEquals(samples(3, 4, 0, 0, 0, 0), buffer.prerollSnapshot())

        buffer.addPreRoll(samples(5), echoOnly = false)
        assertArrayEquals(samples(4, 0, 0, 0, 0, 5), buffer.prerollSnapshot())
    }

    @Test
    fun captureBeginsWithOrderedPreRollThenAppendsContinuationInOrder() {
        val buffer = InterruptionBuffer(prerollCapacitySamples = 8, maxCaptureSamples = 64)
        buffer.addPreRoll(samples(1, 2, 3, 4), echoOnly = false)
        buffer.addPreRoll(samples(5, 6), echoOnly = false)

        assertTrue(buffer.beginCapture())
        assertEquals(6, buffer.capturedSampleCount)
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(7, 8), voiced = true))
        assertEquals(8, buffer.capturedSampleCount)
        assertArrayEquals(samples(1, 2, 3, 4, 5, 6, 7, 8), buffer.captureSnapshot())

        val pcm = requireNotNull(buffer.capturePcm())
        assertArrayEquals(samples(1, 2, 3, 4, 5, 6, 7, 8), pcm.copyOf(buffer.capturedSampleCount))
    }

    @Test
    fun beginningANewCaptureZeroesThePreviousCaptureAllocation() {
        val buffer = InterruptionBuffer(prerollCapacitySamples = 8, maxCaptureSamples = 64)
        buffer.addPreRoll(samples(1, 2), echoOnly = false)
        assertTrue(buffer.beginCapture())
        buffer.addContinuation(samples(3, 4), voiced = true)
        val first = requireNotNull(buffer.capturePcm())

        assertTrue(buffer.beginCapture())
        assertTrue(first.all { it == 0.toShort() })
        assertArrayEquals(samples(1, 2), buffer.captureSnapshot())
        assertEquals(2, buffer.capturedSampleCount)
    }

    @Test
    fun endpointRequiresTheConfiguredTrailingNonVoiceHangoverAndVoiceResetsIt() {
        val buffer = InterruptionBuffer(
            prerollCapacitySamples = 4,
            maxCaptureSamples = 64,
            endpointHangoverFrames = 3,
        )
        buffer.addPreRoll(samples(1, 2, 3, 4), echoOnly = false)
        assertTrue(buffer.beginCapture())

        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(10, 10), voiced = true))
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(0, 0), voiced = false))
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(11, 11), voiced = true))
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(0, 0), voiced = false))
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(0, 0), voiced = false))
        assertEquals(ContinuationResult.ENDPOINT, buffer.addContinuation(samples(0, 0), voiced = false))

        assertArrayEquals(
            samples(1, 2, 3, 4, 10, 10, 0, 0, 11, 11, 0, 0, 0, 0, 0, 0),
            buffer.captureSnapshot(),
        )
    }

    @Test
    fun preRollDoesNotCountTowardEndpointHangover() {
        val buffer = InterruptionBuffer(
            prerollCapacitySamples = 4,
            maxCaptureSamples = 64,
            endpointHangoverFrames = 2,
        )
        buffer.addPreRoll(samples(1, 2, 3, 4), echoOnly = false)
        assertTrue(buffer.beginCapture())
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(0, 0), voiced = false))
        assertEquals(ContinuationResult.ENDPOINT, buffer.addContinuation(samples(0, 0), voiced = false))
    }

    @Test
    fun defaultEndpointIsAbout900MsOfTrailingNonVoiceAndMaxCaptureIs30Seconds() {
        val buffer = InterruptionBuffer()
        assertTrue(buffer.beginCapture())
        val frame = ShortArray(INTERRUPTION_FRAME_SAMPLES)
        repeat(44) {
            assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(frame, voiced = false))
        }
        assertEquals(ContinuationResult.ENDPOINT, buffer.addContinuation(frame, voiced = false))
        assertEquals(45 * INTERRUPTION_FRAME_SAMPLES, buffer.capturedSampleCount)

        val full = InterruptionBuffer()
        assertTrue(full.beginCapture())
        val voiceFrame = ShortArray(INTERRUPTION_FRAME_SAMPLES) { 1 }
        repeat(1_500) {
            assertEquals(ContinuationResult.CONTINUE, full.addContinuation(voiceFrame, voiced = true))
        }
        assertEquals(INTERRUPTION_MAX_CAPTURE_SAMPLES, full.capturedSampleCount)
        assertEquals(ContinuationResult.OVERFLOW, full.addContinuation(voiceFrame, voiced = true))
    }

    @Test
    fun overflowFailsClosedWithoutAppendingPartialFrame() {
        val buffer = InterruptionBuffer(prerollCapacitySamples = 4, maxCaptureSamples = 8)
        buffer.addPreRoll(samples(1, 2, 3, 4), echoOnly = false)
        assertTrue(buffer.beginCapture())
        assertEquals(ContinuationResult.CONTINUE, buffer.addContinuation(samples(5, 6, 7, 8), voiced = true))
        assertEquals(8, buffer.capturedSampleCount)

        assertEquals(ContinuationResult.OVERFLOW, buffer.addContinuation(samples(9, 10), voiced = true))
        assertEquals(8, buffer.capturedSampleCount)
        assertArrayEquals(samples(1, 2, 3, 4, 5, 6, 7, 8), buffer.captureSnapshot())
    }

    @Test
    fun wipeZeroesMicrophoneMemoryAndResetsRingAndCapture() {
        val buffer = InterruptionBuffer(prerollCapacitySamples = 8, maxCaptureSamples = 64)
        buffer.addPreRoll(samples(1, 2, 3, 4), echoOnly = false)
        buffer.addPreRoll(samples(5, 6), echoOnly = false)
        assertTrue(buffer.beginCapture())
        buffer.addContinuation(samples(7, 8), voiced = true)
        val capture = requireNotNull(buffer.capturePcm())

        buffer.wipe()

        assertTrue(capture.all { it == 0.toShort() })
        assertEquals(0, buffer.prerollSnapshot().size)
        assertEquals(0, buffer.capturedSampleCount)
        assertNull(buffer.capturePcm())

        assertTrue(buffer.beginCapture())
        assertEquals(0, buffer.capturedSampleCount)
        assertArrayEquals(ShortArray(0), buffer.captureSnapshot())
    }

    @Test
    fun normalizedTokensFoldEnglishPunctuationAndGreekAccentsAndFinalSigma() {
        assertEquals(
            listOf("deployment", "finished", "successfully", "now"),
            InterruptionTranscriptVeto.normalizedTokens("Deployment, FINISHED successfully — now!"),
        )
        assertEquals(
            listOf("η", "διαδικασια", "ολοκληρωθηκε", "στο", "τελοσ", "τησ", "διαδικασιασ"),
            InterruptionTranscriptVeto.normalizedTokens(
                "Η διαδικασία ολοκληρώθηκε στο τέλος της διαδικασίας.",
            ),
        )
    }

    @Test
    fun substantialEnglishAndGreekEchoesAreVetoed() {
        val englishChunk = "The deployment finished successfully, and the service restarted."
        assertTrue(
            InterruptionTranscriptVeto.isEcho(
                "DEPLOYMENT, finished successfully!",
                englishChunk,
            )
        )

        val greekChunk = "Η διαδικασία ολοκληρώθηκε σωστά. Το τέλος της διαδικασίας είναι εδώ."
        assertTrue(
            InterruptionTranscriptVeto.isEcho(
                "η διαδικασια ολοκληρωθηκε",
                greekChunk,
            )
        )
        assertTrue(
            InterruptionTranscriptVeto.isEcho(
                "ΤΟ ΤΕΛΟΣ ΤΗΣ ΔΙΑΔΙΚΑΣΙΑΣ",
                greekChunk,
            )
        )
    }

    @Test
    fun oneAndTwoWordEnglishEchoesAreVetoedButUnrelatedShortSpeechIsNot() {
        val chunk = "Please stop the process now and continue with the next step."
        assertTrue(InterruptionTranscriptVeto.isEcho("stop", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("the process now", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("continue with", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("stop now", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("no", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("please continue with the next step", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("explain the deployment error", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("next step please continue", chunk))
    }

    @Test
    fun oneAndTwoWordGreekEchoesAreVetoedButUnrelatedShortSpeechIsNot() {
        val chunk = "Παρακαλώ σταμάτα τώρα και άκου την επόμενη οδηγία."
        assertTrue(InterruptionTranscriptVeto.isEcho("σταμάτα", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("σταμάτα τώρα", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("άκου την", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("την επόμενη οδηγία", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("όχι", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("άκου την πρώτη οδηγία", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("εξήγησέ μου το σφάλμα", chunk))
    }

    @Test
    fun onlyExactContiguousNormalizedOverlapIsVetoed() {
        val chunk = "Please do it now and then check the final result carefully."
        assertTrue(InterruptionTranscriptVeto.isEcho("do it now", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("result carefully", chunk))
        assertTrue(InterruptionTranscriptVeto.isEcho("check the final result carefully", chunk))
        assertFalse(InterruptionTranscriptVeto.isEcho("final result carefully now", chunk))
        assertFalse(
            InterruptionTranscriptVeto.isEcho(
                "Please do it now and then check the final result carefully now",
                chunk,
            ),
        )
        assertFalse(InterruptionTranscriptVeto.isEcho("check final result", chunk))
    }

    @Test
    fun briefTranscriptAllowsOneToThreeEnglishAndGreekWordsWithoutSharedTokens() {
        val playing = "Synthetic reply for interruption verification."
        assertTrue(InterruptionTranscriptVeto.allowsBriefTranscript("stop", playing))
        assertTrue(InterruptionTranscriptVeto.allowsBriefTranscript("please stop now", playing))
        assertTrue(InterruptionTranscriptVeto.allowsBriefTranscript("Σταμάτα τώρα", playing))
        assertTrue(InterruptionTranscriptVeto.allowsBriefTranscript("σταμάτα τώρα παρακαλώ", playing))
    }

    @Test
    fun briefTranscriptRejectsMoreThanThreeWordsOrPunctuationOnly() {
        val playing = "Synthetic reply for interruption verification."
        assertFalse(
            InterruptionTranscriptVeto.allowsBriefTranscript("please stop this now", playing),
        )
        assertFalse(InterruptionTranscriptVeto.allowsBriefTranscript("!!! ... —", playing))
        assertFalse(InterruptionTranscriptVeto.allowsBriefTranscript("   ", playing))
    }

    @Test
    fun briefTranscriptRejectsAnySharedNormalizedTokenWithEnglishOrGreekChunk() {
        val english = "The deployment finished successfully."
        assertFalse(InterruptionTranscriptVeto.allowsBriefTranscript("Stop deployment", english))
        assertFalse(InterruptionTranscriptVeto.allowsBriefTranscript("DEPLOYMENT, stop", english))
        assertTrue(InterruptionTranscriptVeto.allowsBriefTranscript("Stop now", english))

        val greek = "Η διαδικασία ολοκληρώθηκε σωστά."
        assertFalse(
            InterruptionTranscriptVeto.allowsBriefTranscript("Σταμάτα τη διαδικασία", greek),
        )
        assertFalse(
            InterruptionTranscriptVeto.allowsBriefTranscript("σταματα ΔΙΑΔΙΚΑΣΙΑ", greek),
        )
        assertTrue(InterruptionTranscriptVeto.allowsBriefTranscript("Σταμάτα τώρα", greek))
    }
}
