package com.smithofbits.voxsmith.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin candidate-pause gate for 16 kHz mono PCM16 microphone frames and a known
 * playback reference (the whole bounded, resampled active TTS chunk).
 *
 * This gate does not decide that speech is genuine. A `true` from [process] only proposes a
 * provisional pause; the caller remains responsible for the on-device recognizer decision,
 * consumption check, and transcript veto after the pause and acoustic tail. It performs no
 * I/O and never reads or records audio by itself.
 *
 * Frames are exactly 320 samples (20 ms). Speech evidence uses a bounded 10-frame sliding
 * window: six evidence frames are required, including at least three strong frames, and three
 * consecutive silent frames reset the window. [onsetFrames] reports the span from the oldest
 * evidence frame in the triggering window through the current frame, including intervening
 * frames. Evidence requires band-limited energy (220-3600 Hz) above an adaptive noise floor
 * and above the frame's off-band energy, speech-like brightness, bounded spectral flatness
 * (strong frames require flatness <= 0.07, relaxed to <= 0.14 only above 0.85 periodicity),
 * a dominant-bin concentration veto (noisy steady tones stay below threshold), and normalized
 * pitch periodicity (100-400 Hz). Tonal hum, white noise, clicks, and silence do not accumulate
 * evidence. The adaptive floor is lowered quickly and raised cautiously, and it is not raised
 * on speech-evidence or echo frames.
 *
 * Echo is masked using block-decimated, mean-removed normalized correlation (magnitude, so
 * either polarity is accepted) against the reference. The lag search covers 400 ms of reference
 * history behind the estimated playback head and 60 ms ahead of it, including non-frame-aligned
 * lags, and is invariant to attenuation and per-frame gain changes. Correlated frames occupy a
 * window slot as non-evidence, reset streaming filter state, and are not allowed to raise the
 * noise floor. [echo] reports that latest `process` match so callers can zero only confidently
 * echo-only pre-roll frames; [isPlaybackEcho] exposes the same check for masking a playback
 * tail without mutating state.
 * This is a detector, not an echo canceller: when an independent user is quieter than a strongly
 * correlated echo, the echo still dominates the normalized correlation until the user's
 * contribution is large enough.
 *
 * [process] latches after returning `true`; call [clear] to reset for a new gate state. The
 * caller may instead discard the instance. [onsetFrames] is the speech span reported with the
 * latest trigger (six for six consecutive clean frames, larger when non-evidence frames sit
 * between included evidence frames).
 *
 * [voiceContinues] is a separate, non-mutating check for one 20 ms frame captured after a
 * tentative pause and acoustic tail. It reuses the same feature extraction and the current
 * noise floor, accepting a single voiced frame or sustained fricative-like frame above the
 * floor. Voiced continuation requires spectral flatness in 0.0005..0.05 (relaxed to <= 0.14
 * only above 0.70 periodicity) and the dominant-bin concentration veto, which rejects
 * heavily colored AR(1)/room noise even when the floor is low relative to actual room noise.
 * Its fricative path requires a
 * sustained high-band spectral shape (low-band suppression, upper-band rolloff, noise-like
 * flatness, and no dominant-tone concentration). Silence, clicks, tonal frames, and room
 * noise fail in both paths. Call it before [clear], because clearing restores the floor to
 * its uncalibrated minimum.
 *
 * The gate is deterministic and confined to one caller/thread. Buffers and FFT tables are
 * preallocated, so [process] and [voiceContinues] allocate nothing per frame and never alter
 * the supplied arrays; only a wrong microphone frame length throws (programming error).
 */
internal class EchoGate {
    // Preallocated working buffers (owner-confined; overwritten every frame).
    private val bandFrame = DoubleArray(MIC_FRAME_SAMPLES)
    private val fftReal = DoubleArray(FFT_SIZE)
    private val fftImag = DoubleArray(FFT_SIZE)
    private val micDecimated = DoubleArray(DECIMATED_SAMPLES)
    private val fricativeBlocks = DoubleArray(FRICATIVE_BLOCKS)

    // Persistent band-pass state for process(). voiceContinues uses zeroed local state.
    private var hpX1 = 0.0
    private var hpX2 = 0.0
    private var hpY1 = 0.0
    private var hpY2 = 0.0
    private var lpX1 = 0.0
    private var lpX2 = 0.0
    private var lpY1 = 0.0
    private var lpY2 = 0.0

    // Latest analyzed-frame features (plain fields avoid a per-frame result allocation).
    private var featureRawMean = 0.0
    private var featureTotalEnergy = 0.0
    private var featureBandEnergy = 0.0
    private var featureBandRatio = 0.0
    private var featureBrightness = 0.0
    private var featureFlatness = 0.0
    private var featureToneConcentration = 0.0
    private var featurePeriodicity = 0.0

    private var noiseFloor = MIN_NOISE_FLOOR_ENERGY
    private val evidenceWeak = BooleanArray(EVIDENCE_WINDOW_FRAMES)
    private val evidenceStrong = BooleanArray(EVIDENCE_WINDOW_FRAMES)
    private val evidenceFrame = IntArray(EVIDENCE_WINDOW_FRAMES)
    private var evidenceHead = 0
    private var evidenceSize = 0
    private var evidenceCount = 0
    private var strongEvidenceCount = 0
    private var silentFrameRun = 0
    private var frameNumber = 0
    private var latched = false
    private var _onsetFrames = 0
    private var _echo = false

    /**
     * Frame span from the oldest evidence frame in the triggering window through the current
     * frame, including intervening non-evidence frames (6 for six consecutive clean frames).
     */
    val onsetFrames: Int
        get() = _onsetFrames

    /**
     * Whether the latest frame passed to [process] confidently matched the delayed playback
     * reference. [voiceContinues] and [clear] do not represent a new `process` frame.
     */
    val echo: Boolean
        get() = _echo

    /**
     * Processes one 20 ms microphone frame against the active reference chunk.
     *
     * @param mic exactly 320 samples of 16 kHz mono PCM16
     * @param reference whole bounded active TTS chunk, resampled to 16 kHz mono; read only
     * @param referenceEnd estimated exclusive playback head at the end of this mic frame; may
     *   be small, beyond `reference.size` slightly, or outside the valid range (clamped)
     * @return `true` when a candidate pause is detected; latches until [clear]
     */
    fun process(mic: ShortArray, reference: ShortArray, referenceEnd: Int): Boolean {
        checkFrameSize(mic)
        _echo = isPlaybackEcho(mic, reference, referenceEnd)
        val currentFrame = frameNumber
        frameNumber++

        if (_echo) {
            // Confident echo is masked before feature accumulation or noise-floor updates.
            // It occupies a window slot as non-evidence and resets streaming filter state.
            silentFrameRun = 0
            if (!latched) appendEvidence(weak = false, strong = false, frame = currentFrame)
            resetStreamingState()
            return false
        }
        analyzeFrame(mic, persistentFilter = true)

        if (latched) return false

        val weak = isSpeechEvidence()
        val strong = weak && isStrongSpeechEvidence()
        val silent = !weak && featureTotalEnergy <= noiseFloor * SILENCE_GAP_ENERGY_RATIO
        if (silent) {
            silentFrameRun++
            if (silentFrameRun >= SILENCE_GAP_FRAMES) {
                resetEvidenceWindow()
                silentFrameRun = 0
            } else {
                appendEvidence(weak = false, strong = false, frame = currentFrame)
            }
        } else {
            silentFrameRun = 0
            appendEvidence(weak = weak, strong = strong, frame = currentFrame)
        }
        if (!weak) updateNoiseFloor(featureBandEnergy)

        if (weak && evidenceCount >= EVIDENCE_REQUIRED_FRAMES &&
            strongEvidenceCount >= STRONG_REQUIRED_FRAMES
        ) {
            _onsetFrames = currentFrame - oldestEvidenceFrame() + 1
            latched = true
            return true
        }
        return false
    }

    private fun appendEvidence(weak: Boolean, strong: Boolean, frame: Int) {
        if (evidenceSize == EVIDENCE_WINDOW_FRAMES) {
            if (evidenceWeak[evidenceHead]) evidenceCount--
            if (evidenceStrong[evidenceHead]) strongEvidenceCount--
        } else {
            evidenceSize++
        }
        evidenceWeak[evidenceHead] = weak
        evidenceStrong[evidenceHead] = strong
        evidenceFrame[evidenceHead] = frame
        if (weak) {
            evidenceCount++
            if (strong) strongEvidenceCount++
        }
        evidenceHead++
        if (evidenceHead == EVIDENCE_WINDOW_FRAMES) evidenceHead = 0
    }

    private fun oldestEvidenceFrame(): Int {
        var oldest = Int.MAX_VALUE
        var i = 0
        while (i < evidenceSize) {
            if (evidenceWeak[i] && evidenceFrame[i] < oldest) oldest = evidenceFrame[i]
            i++
        }
        return oldest
    }

    private fun resetEvidenceWindow() {
        evidenceHead = 0
        evidenceSize = 0
        evidenceCount = 0
        strongEvidenceCount = 0
    }

    /**
     * Checks one 20 ms frame for a weaker continuation of voice after a tentative pause and
     * acoustic tail. Uses the current noise floor without changing it, evidence window, latch
     * state, [onsetFrames], or [echo]. Does not run reference echo matching.
     *
     * @return true for one voiced frame or a sustained fricative-like frame above the floor;
     *   false for silence, clicks, tonal frames, and room noise
     */
    fun voiceContinues(mic: ShortArray): Boolean {
        checkFrameSize(mic)
        analyzeFrame(mic, persistentFilter = false)
        val flatnessOk = featureFlatness <= CONTINUE_FLATNESS_MAX ||
            (featurePeriodicity >= CONTINUE_HIGH_PERIODICITY_MIN &&
                featureFlatness <= HIGH_PERIODICITY_FLATNESS_MAX)
        val voicedLike = featureBandEnergy > noiseFloor * CONTINUE_NOISE_RATIO &&
            featureBandRatio >= CONTINUE_BAND_RATIO_MIN &&
            featureBrightness >= CONTINUE_BRIGHTNESS_MIN &&
            featureBrightness <= CONTINUE_BRIGHTNESS_MAX &&
            featureFlatness >= CONTINUE_FLATNESS_MIN &&
            flatnessOk &&
            featureToneConcentration <= TONE_CONCENTRATION_MAX &&
            featurePeriodicity >= CONTINUE_PERIODICITY_MIN
        if (voicedLike) return true

        return isFricativeLikeContinuation(mic)
    }

    /** Resets gate state, noise floor, features, filters, and wipes microphone-derived buffers. */
    fun clear() {
        resetStreamingState()
        wipeMicrophoneDerivedBuffers()
        resetFeatureValues()
        resetEvidenceWindow()
        evidenceWeak.fill(false)
        evidenceStrong.fill(false)
        evidenceFrame.fill(0)
        silentFrameRun = 0
        frameNumber = 0
        noiseFloor = MIN_NOISE_FLOOR_ENERGY
        latched = false
        _onsetFrames = 0
        _echo = false
    }

    private fun wipeMicrophoneDerivedBuffers() {
        bandFrame.fill(0.0)
        micDecimated.fill(0.0)
        fftReal.fill(0.0)
        fftImag.fill(0.0)
        fricativeBlocks.fill(0.0)
    }

    private fun resetFeatureValues() {
        featureRawMean = 0.0
        featureTotalEnergy = 0.0
        featureBandEnergy = 0.0
        featureBandRatio = 0.0
        featureBrightness = 0.0
        featureFlatness = 0.0
        featureToneConcentration = 0.0
        featurePeriodicity = 0.0
    }

    private fun resetStreamingState() {
        hpX1 = 0.0
        hpX2 = 0.0
        hpY1 = 0.0
        hpY2 = 0.0
        lpX1 = 0.0
        lpX2 = 0.0
        lpY1 = 0.0
        lpY2 = 0.0
    }

    private fun checkFrameSize(mic: ShortArray) {
        if (mic.size != MIC_FRAME_SAMPLES) {
            throw IllegalArgumentException(
                "EchoGate requires 320-sample (20 ms) 16 kHz microphone frames, got ${mic.size}."
            )
        }
    }

    private fun isSpeechEvidence(): Boolean =
        featureBandEnergy > noiseFloor * SPEECH_NOISE_RATIO &&
            featureBandRatio >= SPEECH_BAND_RATIO_MIN &&
            featureBrightness >= SPEECH_BRIGHTNESS_MIN &&
            featureFlatness >= SPEECH_FLATNESS_MIN &&
            featureFlatness <= SPEECH_FLATNESS_MAX &&
            featureToneConcentration <= TONE_CONCENTRATION_MAX &&
            featurePeriodicity >= SPEECH_PERIODICITY_MIN

    private fun isStrongSpeechEvidence(): Boolean {
        val flatnessOk = featureFlatness <= STRONG_FLATNESS_MAX ||
            (featurePeriodicity >= STRONG_HIGH_PERIODICITY_MIN &&
                featureFlatness <= HIGH_PERIODICITY_FLATNESS_MAX)
        return featureBandRatio >= STRONG_BAND_RATIO_MIN &&
            featureBrightness >= STRONG_BRIGHTNESS_MIN &&
            featurePeriodicity >= STRONG_PERIODICITY_MIN &&
            featureFlatness >= STRONG_FLATNESS_MIN &&
            flatnessOk
    }

    private fun updateNoiseFloor(energy: Double) {
        if (energy < noiseFloor) {
            noiseFloor += (energy - noiseFloor) * NOISE_FLOOR_FALL
        } else {
            // Bound how far one unvoiced transient can lift the floor while still tracking
            // steady ambience upward.
            val tracked = if (energy < noiseFloor * NOISE_FLOOR_RISE_CAP) {
                energy
            } else {
                noiseFloor * NOISE_FLOOR_RISE_CAP
            }
            noiseFloor += (tracked - noiseFloor) * NOISE_FLOOR_RISE
        }
        if (noiseFloor < MIN_NOISE_FLOOR_ENERGY) noiseFloor = MIN_NOISE_FLOOR_ENERGY
    }

    /**
     * Extracts speech-band, brightness, flatness, and periodicity features into fields. With
     * `persistentFilter = false` the band-pass starts from zero state and leaves the streaming
     * filter state untouched, which keeps [voiceContinues] side-effect free.
     */
    private fun analyzeFrame(mic: ShortArray, persistentFilter: Boolean) {
        var sum = 0L
        var i = 0
        while (i < MIC_FRAME_SAMPLES) {
            sum += mic[i].toLong()
            i++
        }
        val mean = sum.toDouble() / MIC_FRAME_SAMPLES
        featureRawMean = mean

        var totalSum = 0.0
        i = 0
        while (i < MIC_FRAME_SAMPLES) {
            val centered = mic[i].toDouble() - mean
            totalSum += centered * centered
            i++
        }
        val totalEnergy = totalSum / MIC_FRAME_SAMPLES
        featureTotalEnergy = totalEnergy

        var hx1 = if (persistentFilter) hpX1 else 0.0
        var hx2 = if (persistentFilter) hpX2 else 0.0
        var hy1 = if (persistentFilter) hpY1 else 0.0
        var hy2 = if (persistentFilter) hpY2 else 0.0
        var lx1 = if (persistentFilter) lpX1 else 0.0
        var lx2 = if (persistentFilter) lpX2 else 0.0
        var ly1 = if (persistentFilter) lpY1 else 0.0
        var ly2 = if (persistentFilter) lpY2 else 0.0

        val highPass = HIGH_PASS
        val lowPass = LOW_PASS
        var bandSum = 0.0
        var bandDiffSum = 0.0
        var previousBand = 0.0
        i = 0
        while (i < MIC_FRAME_SAMPLES) {
            val x = mic[i].toDouble()
            val high = highPass.b0 * x + highPass.b1 * hx1 + highPass.b2 * hx2 -
                highPass.a1 * hy1 - highPass.a2 * hy2
            hx2 = hx1
            hx1 = x
            hy2 = hy1
            hy1 = high
            val band = lowPass.b0 * high + lowPass.b1 * lx1 + lowPass.b2 * lx2 -
                lowPass.a1 * ly1 - lowPass.a2 * ly2
            lx2 = lx1
            lx1 = high
            ly2 = ly1
            ly1 = band

            bandFrame[i] = band
            bandSum += band * band
            if (i > 0) {
                val diff = band - previousBand
                bandDiffSum += diff * diff
            }
            previousBand = band
            i++
        }
        if (persistentFilter) {
            hpX1 = hx1
            hpX2 = hx2
            hpY1 = hy1
            hpY2 = hy2
            lpX1 = lx1
            lpX2 = lx2
            lpY1 = ly1
            lpY2 = ly2
        }

        val bandEnergy = bandSum / MIC_FRAME_SAMPLES
        val bandDiffEnergy = bandDiffSum / MIC_FRAME_SAMPLES
        featureBandEnergy = bandEnergy
        featureBandRatio = if (totalEnergy > ANALYSIS_ENERGY_EPS) {
            bandEnergy / totalEnergy
        } else {
            0.0
        }
        featureBrightness = if (bandEnergy > ANALYSIS_ENERGY_EPS) {
            bandDiffEnergy / bandEnergy
        } else {
            0.0
        }

        if (bandEnergy > ANALYSIS_ENERGY_EPS &&
            featureBandRatio >= PRE_ANALYSIS_BAND_RATIO &&
            featureBrightness >= PRE_ANALYSIS_BRIGHTNESS
        ) {
            val flatness = bandSpectralFlatness()
            featureFlatness = flatness
            featurePeriodicity = if (flatness >= PRE_ANALYSIS_FLATNESS) {
                computePeriodicity()
            } else {
                0.0
            }
        } else {
            featureFlatness = 0.0
            featureToneConcentration = 0.0
            featurePeriodicity = 0.0
        }
    }

    private fun normalizedAutocorrelation(lag: Int): Double {
        val limit = MIC_FRAME_SAMPLES - lag
        var dot = 0.0
        var energyFirst = 0.0
        var energySecond = 0.0
        var n = 0
        while (n < limit) {
            val a = bandFrame[n]
            val b = bandFrame[n + lag]
            dot += a * b
            energyFirst += a * a
            energySecond += b * b
            n++
        }
        val denominator = sqrt(energyFirst * energySecond)
        return if (denominator > ANALYSIS_ENERGY_EPS) dot / denominator else 0.0
    }

    /** Normalized autocorrelation peak for pitch lags 40..160 samples (100..400 Hz). */
    private fun computePeriodicity(): Double {
        var best = 0.0
        var lag = MIN_PITCH_LAG
        while (lag <= MAX_PITCH_LAG) {
            val correlation = normalizedAutocorrelation(lag)
            if (correlation > best) best = correlation
            lag++
        }
        return best
    }

    private fun bandSpectralFlatness(): Double {
        var i = 0
        while (i < FFT_SIZE) {
            val target = BIT_REVERSE[i]
            fftReal[target] = bandFrame[i] * HANN[i]
            fftImag[target] = 0.0
            i++
        }
        runFft()
        featureToneConcentration = spectralPeakConcentration(
            SPEECH_FLATNESS_MIN_BIN,
            SPEECH_FLATNESS_MAX_BIN,
            TONE_PEAK_HALF_WIDTH,
        )
        return spectralFlatness(SPEECH_FLATNESS_MIN_BIN, SPEECH_FLATNESS_MAX_BIN)
    }

    private fun rawFricativeSpectrumMatches(mic: ShortArray): Boolean {
        val mean = featureRawMean
        var i = 0
        while (i < FFT_SIZE) {
            val target = BIT_REVERSE[i]
            fftReal[target] = (mic[i].toDouble() - mean) * HANN[i]
            fftImag[target] = 0.0
            i++
        }
        runFft()
        val low = bandPower(FRICATIVE_LOW_MIN_BIN, FRICATIVE_LOW_MAX_BIN)
        val main = bandPower(FRICATIVE_MAIN_MIN_BIN, FRICATIVE_MAIN_MAX_BIN)
        val upper = bandPower(FRICATIVE_UPPER_MIN_BIN, FRICATIVE_UPPER_MAX_BIN)
        val total = bandPower(1, FFT_SIZE / 2 - 1)
        if (main <= low * FRICATIVE_LOW_SUPPRESSION_MIN) return false
        if (main <= upper * FRICATIVE_UPPER_SUPPRESSION_MIN) return false
        if (main <= total * FRICATIVE_TOTAL_FRACTION_MIN) return false
        val flatness = spectralFlatness(
            FRICATIVE_MAIN_MIN_BIN,
            FRICATIVE_MAIN_MAX_BIN,
        )
        if (flatness < FRICATIVE_FLATNESS_MIN || flatness > FRICATIVE_FLATNESS_MAX) {
            return false
        }
        val concentration = spectralPeakConcentration(
            FRICATIVE_MAIN_MIN_BIN,
            FRICATIVE_MAIN_MAX_BIN,
            TONE_PEAK_HALF_WIDTH,
        )
        return concentration <= FRICATIVE_TONE_CONCENTRATION_MAX
    }

    private fun binPower(bin: Int): Double {
        val re = fftReal[bin]
        val im = fftImag[bin]
        return re * re + im * im
    }

    private fun bandPower(minBin: Int, maxBin: Int): Double {
        var sum = 0.0
        var bin = minBin
        while (bin <= maxBin) {
            sum += binPower(bin)
            bin++
        }
        return sum
    }

    /** Largest sum of `2*halfWidth+1` adjacent bins divided by the band's total power. */
    private fun spectralPeakConcentration(minBin: Int, maxBin: Int, halfWidth: Int): Double {
        val total = bandPower(minBin, maxBin)
        if (total <= 0.0) return 0.0
        var best = 0.0
        var center = minBin
        while (center <= maxBin) {
            val start = maxOf(minBin, center - halfWidth)
            val end = minOf(maxBin, center + halfWidth)
            var sum = 0.0
            var bin = start
            while (bin <= end) {
                sum += binPower(bin)
                bin++
            }
            if (sum > best) best = sum
            center++
        }
        return best / total
    }

    private fun runFft() {
        var length = 2
        while (length <= FFT_SIZE) {
            val half = length shr 1
            val twiddleStep = FFT_SIZE / length
            var start = 0
            while (start < FFT_SIZE) {
                val secondStart = start + half
                var j = 0
                var k = 0
                while (j < half) {
                    val wr = FFT_COS[k]
                    val wi = FFT_SIN[k]
                    val first = start + j
                    val second = secondStart + j
                    val br = fftReal[second]
                    val bi = fftImag[second]
                    val tr = br * wr - bi * wi
                    val ti = br * wi + bi * wr
                    val ar = fftReal[first]
                    val ai = fftImag[first]
                    fftReal[first] = ar + tr
                    fftImag[first] = ai + ti
                    fftReal[second] = ar - tr
                    fftImag[second] = ai - ti
                    j++
                    k += twiddleStep
                }
                start += length
            }
            length = length shl 1
        }
    }

    private fun spectralFlatness(minBin: Int, maxBin: Int): Double {
        var logSum = 0.0
        var linearSum = 0.0
        var count = 0
        var bin = minBin
        while (bin <= maxBin) {
            val re = fftReal[bin]
            val im = fftImag[bin]
            val power = re * re + im * im + SPECTRAL_POWER_FLOOR
            logSum += ln(power)
            linearSum += power
            count++
            bin++
        }
        if (count == 0 || linearSum <= 0.0) return 0.0
        val arithmeticMean = linearSum / count
        val geometricMean = exp(logSum / count)
        return geometricMean / arithmeticMean
    }

    /**
     * Checks whether one 320-sample mic frame is a delayed, attenuated, polarity-tolerant copy
     * of the reference around the estimated playback head (within 400 ms past and 60 ms ahead).
     * Uses only scratch state and does not mutate evidence, the noise floor, latch, [echo],
     * [onsetFrames], filters, or features. Intended for masking the playback tail after a pause;
     * [process] calls this before feature extraction. Throws on a wrong mic frame length.
     */
    fun isPlaybackEcho(mic: ShortArray, reference: ShortArray, referenceEnd: Int): Boolean {
        checkFrameSize(mic)
        val referenceLength = reference.size
        if (referenceLength < ECHO_MIN_REFERENCE_OVERLAP) return false

        val lowLong = maxOf(
            0L,
            referenceEnd.toLong() - MIC_FRAME_SAMPLES - ECHO_PAST_SAMPLES
        )
        val highLong = minOf(
            (referenceLength - ECHO_MIN_REFERENCE_OVERLAP).toLong(),
            referenceEnd.toLong() - MIC_FRAME_SAMPLES + ECHO_FUTURE_SAMPLES
        )
        if (lowLong > highLong) return false

        var sum = 0.0
        var k = 0
        while (k < DECIMATED_SAMPLES) {
            val base = k shl 2
            val block = (
                mic[base].toInt() + mic[base + 1].toInt() +
                    mic[base + 2].toInt() + mic[base + 3].toInt()
                ).toDouble()
            micDecimated[k] = block
            sum += block
            k++
        }
        val mean = sum / DECIMATED_SAMPLES
        var micBlockEnergy = 0.0
        k = 0
        while (k < DECIMATED_SAMPLES) {
            val centered = micDecimated[k] - mean
            micDecimated[k] = centered
            micBlockEnergy += centered * centered
            k++
        }
        // micBlockEnergy is ~320 * mic variance in block-sum units; skip near-silence.
        if (micBlockEnergy < MIN_ECHO_MIC_VARIANCE * MIC_FRAME_SAMPLES) return false

        val thresholdSq = ECHO_CORRELATION * ECHO_CORRELATION
        val inverseCount = 1.0 / DECIMATED_SAMPLES
        val low = lowLong.toInt()
        val high = highLong.toInt()
        var start = low
        while (start <= high) {
            var refSum = 0.0
            var refSquareSum = 0.0
            var dot = 0.0
            var index = start
            k = 0
            while (k < DECIMATED_SAMPLES) {
                val block: Double = if (index + 3 < referenceLength) {
                    (
                        reference[index].toInt() + reference[index + 1].toInt() +
                            reference[index + 2].toInt() + reference[index + 3].toInt()
                        ).toDouble()
                } else {
                    var partial = 0
                    if (index < referenceLength) partial += reference[index].toInt()
                    if (index + 1 < referenceLength) partial += reference[index + 1].toInt()
                    if (index + 2 < referenceLength) partial += reference[index + 2].toInt()
                    if (index + 3 < referenceLength) partial += reference[index + 3].toInt()
                    partial.toDouble()
                }
                refSum += block
                refSquareSum += block * block
                dot += block * micDecimated[k]
                index += 4
                k++
            }
            val refVariance = refSquareSum - refSum * refSum * inverseCount
            if (refVariance > MIN_REFERENCE_VARIANCE &&
                dot * dot >= thresholdSq * micBlockEnergy * refVariance
            ) {
                return true
            }
            start += ECHO_LAG_STEP
        }
        return false
    }

    private fun isFricativeLikeContinuation(mic: ShortArray): Boolean {
        val totalEnergy = featureTotalEnergy
        if (totalEnergy <= ANALYSIS_ENERGY_EPS) return false

        var diffTotal = 0.0
        val blockSize = MIC_FRAME_SAMPLES / FRICATIVE_BLOCKS
        var blockIndex = 0
        while (blockIndex < FRICATIVE_BLOCKS) {
            val blockStart = blockIndex * blockSize
            val blockEnd = blockStart + blockSize
            var blockSum = 0.0
            var i = if (blockStart == 0) 1 else blockStart
            while (i < blockEnd) {
                val diff = mic[i].toDouble() - mic[i - 1].toDouble()
                blockSum += diff * diff
                i++
            }
            fricativeBlocks[blockIndex] = blockSum
            diffTotal += blockSum
            blockIndex++
        }
        if (diffTotal <= ANALYSIS_ENERGY_EPS) return false

        // First-difference energy is 4*sin^2(pi*f/fs) times signal energy; /4 is a bounded
        // high-frequency energy proxy that does not need the speech-band filter.
        val highEnergy = diffTotal / (4.0 * MIC_FRAME_SAMPLES)
        val highRatio = highEnergy / totalEnergy
        if (highEnergy <= noiseFloor * CONTINUE_NOISE_RATIO) return false
        if (highRatio < FRICATIVE_HIGH_RATIO_MIN) return false

        var activeBlocks = 0
        blockIndex = 0
        val blockFloor = diffTotal * FRICATIVE_BLOCK_MIN_SHARE
        while (blockIndex < FRICATIVE_BLOCKS) {
            if (fricativeBlocks[blockIndex] >= blockFloor) activeBlocks++
            blockIndex++
        }
        if (activeBlocks < FRICATIVE_MIN_ACTIVE_BLOCKS) return false

        // Sustained, noise-like high-band shape rather than white/colored noise or a tone.
        return rawFricativeSpectrumMatches(mic)
    }

    private data class Biquad(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
    )

    private companion object {
        private const val MIC_FRAME_SAMPLES = 320
        private const val DECIMATED_SAMPLES = MIC_FRAME_SAMPLES / 4
        private const val FRICATIVE_BLOCKS = 4

        private const val MIN_NOISE_FLOOR_ENERGY = 8.0
        private const val ANALYSIS_ENERGY_EPS = 1e-9

        // Speech / tone / noise features. Weak evidence is bounded by a 10-frame window and
        // needs six evidence frames including at least three strong ones.
        private const val SPEECH_NOISE_RATIO = 3.0
        private const val SPEECH_BAND_RATIO_MIN = 0.30
        private const val SPEECH_BRIGHTNESS_MIN = 0.02
        private const val SPEECH_FLATNESS_MIN = 0.0005
        private const val SPEECH_FLATNESS_MAX = 0.22
        private const val SPEECH_PERIODICITY_MIN = 0.12
        private const val STRONG_BAND_RATIO_MIN = 0.35
        private const val STRONG_BRIGHTNESS_MIN = 0.025
        private const val STRONG_FLATNESS_MIN = 0.0015
        private const val STRONG_FLATNESS_MAX = 0.07
        private const val STRONG_PERIODICITY_MIN = 0.25
        private const val STRONG_HIGH_PERIODICITY_MIN = 0.85
        private const val CONTINUE_HIGH_PERIODICITY_MIN = 0.70
        private const val HIGH_PERIODICITY_FLATNESS_MAX = 0.14
        private const val TONE_CONCENTRATION_MAX = 0.85
        private const val TONE_PEAK_HALF_WIDTH = 1
        private const val PRE_ANALYSIS_BAND_RATIO = 0.30
        private const val PRE_ANALYSIS_BRIGHTNESS = 0.02
        private const val PRE_ANALYSIS_FLATNESS = 0.0005
        private const val MIN_PITCH_LAG = 40
        private const val MAX_PITCH_LAG = 160
        private const val EVIDENCE_WINDOW_FRAMES = 10
        private const val EVIDENCE_REQUIRED_FRAMES = 6
        private const val STRONG_REQUIRED_FRAMES = 3
        private const val SILENCE_GAP_FRAMES = 3
        private const val SILENCE_GAP_ENERGY_RATIO = 1.5

        // Adaptive noise floor: quick fall, cautious rise, bounded rise per frame.
        private const val NOISE_FLOOR_FALL = 0.25
        private const val NOISE_FLOOR_RISE = 0.08
        private const val NOISE_FLOOR_RISE_CAP = 4.0

        // voiceContinues: one-frame continuation above the floor plus bounded spectral flatness.
        // Heavily colored AR(1) room noise has higher flatness or lacks very high periodicity.
        private const val CONTINUE_NOISE_RATIO = 1.8
        private const val CONTINUE_BAND_RATIO_MIN = 0.30
        private const val CONTINUE_FLATNESS_MIN = 0.0005
        private const val CONTINUE_FLATNESS_MAX = 0.05
        private const val CONTINUE_BRIGHTNESS_MIN = 0.02
        private const val CONTINUE_BRIGHTNESS_MAX = 0.45
        private const val CONTINUE_PERIODICITY_MIN = 0.15
        private const val FRICATIVE_HIGH_RATIO_MIN = 0.30
        private const val FRICATIVE_BLOCK_MIN_SHARE = 0.08
        private const val FRICATIVE_MIN_ACTIVE_BLOCKS = 3
        private const val FRICATIVE_LOW_SUPPRESSION_MIN = 30.0
        private const val FRICATIVE_UPPER_SUPPRESSION_MIN = 10.0
        private const val FRICATIVE_TOTAL_FRACTION_MIN = 0.70
        private const val FRICATIVE_FLATNESS_MIN = 0.12
        private const val FRICATIVE_FLATNESS_MAX = 0.50
        private const val FRICATIVE_TONE_CONCENTRATION_MAX = 0.75

        // Echo matching: 400 ms past and 60 ms future around the estimated playback head.
        private const val ECHO_PAST_SAMPLES = 6_400
        private const val ECHO_FUTURE_SAMPLES = 960
        private const val ECHO_LAG_STEP = 2
        private const val ECHO_MIN_REFERENCE_OVERLAP = 160
        private const val ECHO_CORRELATION = 0.62
        private const val MIN_ECHO_MIC_VARIANCE = 5.0
        private const val MIN_REFERENCE_VARIANCE = 1.0

        private const val SAMPLE_RATE_HZ = 16_000.0
        private const val HIGH_PASS_CUTOFF_HZ = 220.0
        private const val LOW_PASS_CUTOFF_HZ = 3_600.0
        private const val FILTER_Q = 0.7071067811865476

        private const val FFT_SIZE = 256
        private const val SPECTRAL_POWER_FLOOR = 1e-9
        private const val SPEECH_FLATNESS_MIN_BIN = 4
        private const val SPEECH_FLATNESS_MAX_BIN = 57
        private const val FRICATIVE_LOW_MIN_BIN = 2
        private const val FRICATIVE_LOW_MAX_BIN = 12
        private const val FRICATIVE_MAIN_MIN_BIN = 36
        private const val FRICATIVE_MAIN_MAX_BIN = 113
        private const val FRICATIVE_UPPER_MIN_BIN = 116
        private const val FRICATIVE_UPPER_MAX_BIN = 127

        private fun highPass(cutoffHz: Double): Biquad {
            val w0 = 2.0 * PI * cutoffHz / SAMPLE_RATE_HZ
            val cosine = cos(w0)
            val alpha = sin(w0) / (2.0 * FILTER_Q)
            val a0 = 1.0 + alpha
            val b0 = (1.0 + cosine) / 2.0
            return Biquad(
                b0 = b0 / a0,
                b1 = -(1.0 + cosine) / a0,
                b2 = b0 / a0,
                a1 = -2.0 * cosine / a0,
                a2 = (1.0 - alpha) / a0,
            )
        }

        private fun lowPass(cutoffHz: Double): Biquad {
            val w0 = 2.0 * PI * cutoffHz / SAMPLE_RATE_HZ
            val cosine = cos(w0)
            val alpha = sin(w0) / (2.0 * FILTER_Q)
            val a0 = 1.0 + alpha
            val b0 = (1.0 - cosine) / 2.0
            return Biquad(
                b0 = b0 / a0,
                b1 = (1.0 - cosine) / a0,
                b2 = b0 / a0,
                a1 = -2.0 * cosine / a0,
                a2 = (1.0 - alpha) / a0,
            )
        }

        private val HIGH_PASS = highPass(HIGH_PASS_CUTOFF_HZ)
        private val LOW_PASS = lowPass(LOW_PASS_CUTOFF_HZ)

        private val HANN = DoubleArray(FFT_SIZE) { i ->
            0.5 - 0.5 * cos(2.0 * PI * i / (FFT_SIZE - 1))
        }

        private val BIT_REVERSE = IntArray(FFT_SIZE) { i ->
            var value = i
            var reversed = 0
            var bit = 0
            while (bit < 8) {
                reversed = (reversed shl 1) or (value and 1)
                value = value ushr 1
                bit++
            }
            reversed
        }

        private val FFT_COS = DoubleArray(FFT_SIZE / 2) { k ->
            cos(2.0 * PI * k / FFT_SIZE)
        }
        private val FFT_SIN = DoubleArray(FFT_SIZE / 2) { k ->
            -sin(2.0 * PI * k / FFT_SIZE)
        }
    }
}
