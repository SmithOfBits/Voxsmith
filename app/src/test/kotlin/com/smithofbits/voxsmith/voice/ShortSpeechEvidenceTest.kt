package com.smithofbits.voxsmith.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortSpeechEvidenceTest {
    private fun feed(
        evidence: ShortSpeechEvidence,
        micRms: List<Int>,
        referenceRms: List<Int> = List(micRms.size) { 1_000 },
        echoFlags: List<Boolean> = List(micRms.size) { false },
        frames: IntRange = micRms.indices,
    ) {
        require(micRms.size == referenceRms.size)
        require(micRms.size == echoFlags.size)
        val reference = ShortArray(referenceRms.size * INTERRUPTION_FRAME_SAMPLES)
        for ((frameIndex, rms) in referenceRms.withIndex()) {
            val start = frameIndex * INTERRUPTION_FRAME_SAMPLES
            reference.fill(rms.toShort(), start, start + INTERRUPTION_FRAME_SAMPLES)
        }
        val mic = ShortArray(INTERRUPTION_FRAME_SAMPLES)
        for (frameIndex in frames) {
            mic.fill(micRms[frameIndex].toShort())
            evidence.record(
                mic = mic,
                reference = reference,
                referenceEnd = (frameIndex + 1) * INTERRUPTION_FRAME_SAMPLES,
                echo = echoFlags[frameIndex],
            )
        }
    }

    private fun defaultMic(rms: Int = 100): MutableList<Int> = MutableList(60) { rms }

    private fun defaultReference(rms: Int = 1_000): MutableList<Int> = MutableList(60) { rms }

    private fun strongTailMic(frames: IntRange = 57..59): MutableList<Int> {
        val mic = defaultMic()
        for (index in frames) mic[index] = 1_000
        return mic
    }

    @Test
    fun strongRecentNonMaskedFramesAllowBriefSpeech() {
        val evidence = ShortSpeechEvidence()
        feed(evidence, strongTailMic())
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun quietBaselineAllowsNearEndSpeechAboveAbsoluteFloor() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic(rms = 20)
        for (index in 56..59) mic[index] = 600
        feed(evidence, mic)
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun weakRelativeOrAbsoluteRecentSpeechIsRejected() {
        val weakRelative = ShortSpeechEvidence()
        val mic = defaultMic(rms = 200)
        for (index in 55..59) mic[index] = 1_000
        feed(weakRelative, mic)
        assertFalse(weakRelative.allowsBriefSpeech())

        val weakAbsolute = ShortSpeechEvidence()
        val quiet = defaultMic(rms = 20)
        for (index in 56..59) quiet[index] = 450
        feed(weakAbsolute, quiet)
        assertFalse(weakAbsolute.allowsBriefSpeech())
    }

    @Test
    fun tooLittleHistoryIsRejectedUntilSixtyFramesExist() {
        val evidence = ShortSpeechEvidence()
        val mic = strongTailMic(frames = 50..59)
        feed(evidence, mic, frames = 0..58)
        assertFalse(evidence.allowsBriefSpeech())

        feed(evidence, mic, frames = 59..59)
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun clearResetsEvidenceAndRequiresFullFreshHistory() {
        val evidence = ShortSpeechEvidence()
        val mic = strongTailMic()
        feed(evidence, mic)
        assertTrue(evidence.allowsBriefSpeech())

        evidence.clear()
        assertFalse(evidence.allowsBriefSpeech())

        feed(evidence, mic, frames = 0..58)
        assertFalse(evidence.allowsBriefSpeech())
        feed(evidence, mic, frames = 59..59)
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun clickOrTooFewRecentFramesIsRejected() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        mic[58] = 3_000
        mic[59] = 3_000
        feed(evidence, mic)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun strongFramesOutsideLastTwoHundredMsDoNotCount() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in 40..49) mic[index] = 1_000
        feed(evidence, mic)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun maskedEchoFramesAreNotCountedAsShortNearEndSpeech() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in 57..59) mic[index] = 1_000
        val echo = MutableList(60) { false }
        for (index in 57..59) echo[index] = true
        feed(evidence, mic, echoFlags = echo)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun loudMaskedEchoInLastTwoHundredMsRejectsOtherwiseStrongEvidence() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in 55..59) mic[index] = 1_000
        mic[54] = 1_200
        val echo = MutableList(60) { false }
        echo[54] = true
        feed(evidence, mic, echoFlags = echo)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun isolatedMaskedLookalikeInsideStrongUnmaskedBurstIsAllowed() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in 54..55) mic[index] = 1_200
        mic[56] = 800
        for (index in 57..59) mic[index] = 1_200
        val echo = MutableList(60) { false }
        echo[56] = true
        feed(evidence, mic, echoFlags = echo)
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun maskedLookalikeBeforeAnyUnmaskedStrongFrameIsRejected() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        mic[54] = 800
        for (index in 55..59) mic[index] = 1_200
        val echo = MutableList(60) { false }
        echo[54] = true
        feed(evidence, mic, echoFlags = echo)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun isolatedMaskedLookalikeNeedsStrongUnmaskedFramesOnBothSides() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in 54..57) mic[index] = 1_200
        mic[58] = 800
        val echo = MutableList(60) { false }
        echo[58] = true
        feed(evidence, mic, echoFlags = echo)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun isolatedMaskedLookalikeWithStrongFramesBracketingBothSidesIsAllowed() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        mic[55] = 1_200
        mic[56] = 800
        mic[57] = 1_200
        mic[58] = 1_200
        val echo = MutableList(60) { false }
        echo[56] = true
        feed(evidence, mic, echoFlags = echo)
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun maskedLookalikeLargerThanNeighboringStrongBurstIsStillAllowed() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in listOf(54, 55, 57, 58, 59)) mic[index] = 1_200
        mic[56] = 1_600
        val echo = MutableList(60) { false }
        echo[56] = true
        feed(evidence, mic, echoFlags = echo)
        assertTrue(evidence.allowsBriefSpeech())
    }

    @Test
    fun sustainedMaskedJumpIsRejectedEvenWithStrongerUnmaskedFramesAround() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        for (index in listOf(54, 55, 58, 59)) mic[index] = 1_200
        mic[56] = 800
        mic[57] = 800
        val echo = MutableList(60) { false }
        echo[56] = true
        echo[57] = true
        feed(evidence, mic, echoFlags = echo)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun baselineMicPeakIncludesMaskedEchoFrames() {
        val evidence = ShortSpeechEvidence()
        val mic = defaultMic()
        mic[10] = 1_000
        for (index in 55..59) mic[index] = 1_000
        val echo = MutableList(60) { false }
        echo[10] = true
        feed(evidence, mic, echoFlags = echo)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun inactivePlaybackReferenceHistoryIsRejected() {
        val evidence = ShortSpeechEvidence()
        feed(evidence, strongTailMic(), referenceRms = MutableList(60) { 500 })
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun referencePeakJumpRelativeToPriorBaselineIsRejected() {
        val evidence = ShortSpeechEvidence()
        val reference = defaultReference()
        for (index in 55..59) reference[index] = 2_000
        feed(evidence, strongTailMic(), referenceRms = reference)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun referenceActivityOnlyInLastThreeHundredMsBeforeCommandIsRejected() {
        val evidence = ShortSpeechEvidence()
        val reference = defaultReference(rms = 100)
        for (index in 25..59) reference[index] = 1_000
        feed(evidence, strongTailMic(), referenceRms = reference)
        assertFalse(evidence.allowsBriefSpeech())
    }

    @Test
    fun recentReferenceActivityDoesNotReplaceBaselineActiveFrameRequirement() {
        val evidence = ShortSpeechEvidence()
        val reference = defaultReference(rms = 500)
        for (index in 0..2) reference[index] = 1_000
        for (index in 40..59) reference[index] = 1_000
        feed(evidence, strongTailMic(), referenceRms = reference)
        assertFalse(evidence.allowsBriefSpeech())
    }
}
