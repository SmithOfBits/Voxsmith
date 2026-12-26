package com.smithofbits.voxsmith.voice

/**
 * Bounded pre-pause evidence for the narrow case where a very short command is physically over
 * before normal post-tail verification can observe it.
 *
 * Only 60 fixed energy/echo slots are retained (no PCM copies, no per-frame allocations): the
 * previous 40 frames are the baseline and the most recent 20 frames are the possible command.
 * The helper requires at least six active reference frames in that baseline alone (at least
 * three in its earliest 500 ms), comparable prior/recent reference peaks, a quiet enough raw
 * baseline (including masked echo), bounded masked-echo jump (one isolated masked lookalike may
 * pass only when strong unmasked near-end frames bracket it on both sides, with at least three
 * strong unmasked frames overall), and at least three recent non-masked frames that are at least
 * 6.3x (16 dB) above the baseline mic peak and at least 500 RMS. It does not use route or AEC
 * state and makes no identity or volume inference.
 */
internal class ShortSpeechEvidence {
    private val micEnergy = DoubleArray(HISTORY_FRAMES)
    private val referenceEnergy = DoubleArray(HISTORY_FRAMES)
    private val echoFlags = BooleanArray(HISTORY_FRAMES)
    private var writeIndex = 0
    private var filled = 0

    /** Records raw mic/reference frame energies after gate.process on each pre-pause frame. */
    fun record(mic: ShortArray, reference: ShortArray, referenceEnd: Int, echo: Boolean) {
        require(mic.size == INTERRUPTION_FRAME_SAMPLES) {
            "ShortSpeechEvidence expects $INTERRUPTION_FRAME_SAMPLES-sample frames"
        }
        val index = writeIndex
        micEnergy[index] = meanSquare(mic, 0, mic.size)
        referenceEnergy[index] = referenceFrameEnergy(reference, referenceEnd)
        echoFlags[index] = echo
        writeIndex = (index + 1) % HISTORY_FRAMES
        if (filled < HISTORY_FRAMES) filled++
    }

    /** True only when full history shows strong, non-echo, short near-end speech. */
    fun allowsBriefSpeech(): Boolean {
        if (filled < HISTORY_FRAMES) return false

        var baselineMicPeak = 0.0
        var baselineReferencePeak = 0.0
        var recentReferencePeak = 0.0
        var baselineActiveReferenceFrames = 0
        var earlyBaselineActiveFrames = 0

        for (logical in 0 until BASELINE_FRAMES) {
            val index = physical(logical)
            val mic = micEnergy[index]
            if (mic > baselineMicPeak) baselineMicPeak = mic
            val reference = referenceEnergy[index]
            if (reference > baselineReferencePeak) baselineReferencePeak = reference
            if (reference >= REFERENCE_ACTIVE_ENERGY) {
                baselineActiveReferenceFrames++
                if (logical < EARLY_BASELINE_FRAMES) {
                    earlyBaselineActiveFrames++
                }
            }
        }
        for (logical in BASELINE_FRAMES until HISTORY_FRAMES) {
            val reference = referenceEnergy[physical(logical)]
            if (reference > recentReferencePeak) recentReferencePeak = reference
        }

        if (baselineActiveReferenceFrames < MIN_ACTIVE_REFERENCE_FRAMES) return false
        if (earlyBaselineActiveFrames < MIN_EARLY_BASELINE_ACTIVE_FRAMES) return false
        if (baselineReferencePeak < PRIOR_REFERENCE_PEAK_ENERGY_RATIO * recentReferencePeak) {
            return false
        }

        // A sudden masked TTS volume jump in the last 200 ms can mimic near-end energy. One
        // isolated masked lookalike is tolerated only inside a burst of strong unmasked near-end
        // frames bracketing it on both sides; a jump before or after the burst, multiple masked
        // frames, or an echo-dominated burst still rejects.
        val requiredNearEndEnergy = maxOf(
            ABSOLUTE_MIN_MIC_ENERGY,
            NEAR_END_ENERGY_RATIO * baselineMicPeak,
        )
        val maskedEchoLimit = MASKED_ECHO_ENERGY_RATIO * baselineMicPeak
        var maskedLoudFrames = 0
        var maskedLoudPosition = -1
        for (position in 0 until COMMAND_WINDOW_FRAMES) {
            val index = physical(COMMAND_START + position)
            if (echoFlags[index] && micEnergy[index] > maskedEchoLimit) {
                maskedLoudFrames++
                if (maskedLoudFrames > MAX_ISOLATED_MASKED_FRAMES) return false
                maskedLoudPosition = position
            }
        }
        if (maskedLoudFrames == 1) {
            var strongBefore = 0
            var strongAfter = 0
            for (position in 0 until COMMAND_WINDOW_FRAMES) {
                if (position == maskedLoudPosition) continue
                val index = physical(COMMAND_START + position)
                val strongUnmasked = !echoFlags[index] && micEnergy[index] >= requiredNearEndEnergy
                if (!strongUnmasked) continue
                if (position < maskedLoudPosition) {
                    strongBefore++
                } else {
                    strongAfter++
                }
            }
            if (strongBefore < MIN_STRONG_FRAMES_PER_SIDE ||
                strongAfter < MIN_STRONG_FRAMES_PER_SIDE
            ) {
                return false
            }
        }

        var strongNearEndFrames = 0
        for (position in 0 until COMMAND_WINDOW_FRAMES) {
            val index = physical(COMMAND_START + position)
            if (!echoFlags[index] && micEnergy[index] >= requiredNearEndEnergy) {
                strongNearEndFrames++
            }
        }
        return strongNearEndFrames >= MIN_STRONG_NEAR_END_FRAMES
    }

    /** Clears all retained energies and history; a full 60-frame history is required again. */
    fun clear() {
        micEnergy.fill(0.0)
        referenceEnergy.fill(0.0)
        echoFlags.fill(false)
        writeIndex = 0
        filled = 0
    }

    private fun physical(logicalIndex: Int): Int =
        (writeIndex + logicalIndex) % HISTORY_FRAMES

    private fun meanSquare(samples: ShortArray, start: Int, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        var index = start
        val end = start + count
        while (index < end) {
            val value = samples[index].toDouble()
            sum += value * value
            index++
        }
        return sum / count
    }

    private fun referenceFrameEnergy(reference: ShortArray, referenceEnd: Int): Double {
        val end = referenceEnd.coerceIn(0, reference.size)
        val start = end - INTERRUPTION_FRAME_SAMPLES
        if (start < 0) return 0.0
        return meanSquare(reference, start, INTERRUPTION_FRAME_SAMPLES)
    }

    private companion object {
        const val HISTORY_FRAMES = 60 // 1.2 s
        const val BASELINE_FRAMES = 40 // previous 800 ms
        const val COMMAND_WINDOW_FRAMES = 10 // last 200 ms of recent 20
        const val COMMAND_START = HISTORY_FRAMES - COMMAND_WINDOW_FRAMES
        const val EARLY_BASELINE_FRAMES = 25 // oldest 500 ms of baseline, excluding last 300 ms

        const val REFERENCE_ACTIVE_RMS = 800.0
        const val REFERENCE_ACTIVE_ENERGY = REFERENCE_ACTIVE_RMS * REFERENCE_ACTIVE_RMS
        const val MIN_ACTIVE_REFERENCE_FRAMES = 6 // in the 40-frame baseline only
        const val MIN_EARLY_BASELINE_ACTIVE_FRAMES = 3
        const val PRIOR_REFERENCE_PEAK_RMS_RATIO = 0.8
        const val PRIOR_REFERENCE_PEAK_ENERGY_RATIO =
            PRIOR_REFERENCE_PEAK_RMS_RATIO * PRIOR_REFERENCE_PEAK_RMS_RATIO

        const val NEAR_END_RMS_RATIO = 6.3
        const val NEAR_END_ENERGY_RATIO = NEAR_END_RMS_RATIO * NEAR_END_RMS_RATIO
        const val ABSOLUTE_MIN_MIC_RMS = 500.0
        const val ABSOLUTE_MIN_MIC_ENERGY = ABSOLUTE_MIN_MIC_RMS * ABSOLUTE_MIN_MIC_RMS
        const val MIN_STRONG_NEAR_END_FRAMES = 3

        const val MASKED_ECHO_RMS_RATIO = 3.0
        const val MASKED_ECHO_ENERGY_RATIO = MASKED_ECHO_RMS_RATIO * MASKED_ECHO_RMS_RATIO
        const val MAX_ISOLATED_MASKED_FRAMES = 1
        const val MIN_STRONG_FRAMES_PER_SIDE = 1 // plus MIN_STRONG_NEAR_END_FRAMES overall
    }
}
