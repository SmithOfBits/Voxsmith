package com.smithofbits.voxsmith.voice

import java.text.Normalizer
import java.util.Locale

internal const val INTERRUPTION_SAMPLE_RATE = 16_000
internal const val INTERRUPTION_FRAME_SAMPLES = 320
internal const val INTERRUPTION_FRAME_MS = 20L
internal const val INTERRUPTION_PREROLL_SAMPLES = INTERRUPTION_SAMPLE_RATE * 800 / 1_000
internal const val INTERRUPTION_MAX_CAPTURE_SAMPLES = INTERRUPTION_SAMPLE_RATE * 30
internal const val INTERRUPTION_NONVOICE_HANGOVER_FRAMES =
    (900L / INTERRUPTION_FRAME_MS).toInt()

internal enum class ContinuationResult {
    CONTINUE,
    ENDPOINT,
    OVERFLOW,
}

/**
 * Worker-owned PCM memory for one interruption candidate.
 *
 * The pre-roll is a strict 800 ms (12,800-sample) chronological ring; echo-only frames advance
 * it as silence. When a candidate is detected, [beginCapture] copies the ordered pre-roll once
 * and [addContinuation] appends subsequent frames into a bounded 30 s capture region. [wipe]
 * zeroes both regions and releases the capture allocation.
 *
 * Frames are 20 ms (320 samples) for endpoint accounting.
 */
internal class InterruptionBuffer(
    private val prerollCapacitySamples: Int = INTERRUPTION_PREROLL_SAMPLES,
    private val maxCaptureSamples: Int = INTERRUPTION_MAX_CAPTURE_SAMPLES,
    private val endpointHangoverFrames: Int = INTERRUPTION_NONVOICE_HANGOVER_FRAMES,
) {
    init {
        require(prerollCapacitySamples > 0) { "prerollCapacitySamples must be positive" }
        require(maxCaptureSamples > 0) { "maxCaptureSamples must be positive" }
        require(prerollCapacitySamples <= maxCaptureSamples) {
            "prerollCapacitySamples must not exceed maxCaptureSamples"
        }
        require(endpointHangoverFrames > 0) { "endpointHangoverFrames must be positive" }
    }

    private val preroll = ShortArray(prerollCapacitySamples)
    private var prerollStart = 0
    private var prerollSize = 0

    private var capture: ShortArray? = null
    private var captureSize = 0
    private var nonVoiceFrames = 0
    private var capturing = false

    /**
     * Advances the pre-roll ring by one mic frame in chronological order. Echo-only frames
     * advance as silence so the ring always spans at most 800 ms of real time and never
     * splices older frames onto newer speech. The ring keeps the last
     * [prerollCapacitySamples] samples in oldest-to-newest order.
     */
    fun addPreRoll(frame: ShortArray, echoOnly: Boolean) {
        if (frame.isEmpty()) return
        for (sample in frame) {
            val value = if (echoOnly) 0 else sample
            if (prerollSize < prerollCapacitySamples) {
                val index = (prerollStart + prerollSize) % prerollCapacitySamples
                preroll[index] = value
                prerollSize++
            } else {
                preroll[prerollStart] = value
                prerollStart = (prerollStart + 1) % prerollCapacitySamples
            }
        }
    }

    /** Ordered copy of the current pre-roll, oldest sample first. */
    fun prerollSnapshot(): ShortArray {
        val result = ShortArray(prerollSize)
        for (i in 0 until prerollSize) {
            result[i] = preroll[(prerollStart + i) % prerollCapacitySamples]
        }
        return result
    }

    /**
     * Starts candidate capture by copying the current pre-roll in order. Any previous captured
     * PCM is zeroed first. Returns false only when the pre-roll cannot fit the capture bound,
     * which cannot happen with the default capacities.
     */
    fun beginCapture(): Boolean {
        if (capturing) wipeCapture()
        if (prerollSize > maxCaptureSamples) {
            wipe()
            return false
        }
        val target = ShortArray(maxCaptureSamples)
        for (i in 0 until prerollSize) {
            target[i] = preroll[(prerollStart + i) % prerollCapacitySamples]
        }
        capture = target
        captureSize = prerollSize
        nonVoiceFrames = 0
        capturing = true
        return true
    }

    /**
     * Appends one continuation frame after [beginCapture]. Non-voice frames advance the
     * endpoint hangover; any voiced frame resets it. The frame that reaches the hangover is
     * included in the capture and returns [ContinuationResult.ENDPOINT]. If appending would
     * exceed the capture bound, nothing is copied and [ContinuationResult.OVERFLOW] is returned.
     */
    fun addContinuation(frame: ShortArray, voiced: Boolean): ContinuationResult {
        val target = capture
        if (!capturing || target == null) return ContinuationResult.OVERFLOW
        if (frame.size > maxCaptureSamples - captureSize) return ContinuationResult.OVERFLOW
        for (i in frame.indices) {
            target[captureSize + i] = frame[i]
        }
        captureSize += frame.size
        if (voiced) {
            nonVoiceFrames = 0
            return ContinuationResult.CONTINUE
        }
        nonVoiceFrames++
        return if (nonVoiceFrames >= endpointHangoverFrames) {
            ContinuationResult.ENDPOINT
        } else {
            ContinuationResult.CONTINUE
        }
    }

    /** Backing array for recognition; valid only until [wipe] or the next capture start. */
    fun capturePcm(): ShortArray? = if (capturing) capture else null

    val capturedSampleCount: Int
        get() = if (capturing) captureSize else 0

    /** Ordered copy of the captured samples, bounded by the current capture size. */
    fun captureSnapshot(): ShortArray {
        val target = capture
        if (!capturing || target == null) return ShortArray(0)
        return target.copyOf(captureSize)
    }

    /** Zeroes all mic PCM and resets the ring and capture state. */
    fun wipe() {
        preroll.fill(0)
        prerollStart = 0
        prerollSize = 0
        wipeCapture()
    }

    private fun wipeCapture() {
        capture?.fill(0)
        capture = null
        captureSize = 0
        nonVoiceFrames = 0
        capturing = false
    }
}

/**
 * Secondary normalized transcript-overlap veto for English and Greek. It is only a backstop
 * after the acoustic gate and buffered recognition, never the primary echo guard. Any exact
 * contiguous normalized phrase present in the playing assistant chunk is vetoed, including
 * one- or two-word TTS snippets: the preference is to miss a real barge-in rather than submit
 * the assistant's own words as a new prompt.
 */
internal object InterruptionTranscriptVeto {
    private const val MAX_BRIEF_TRANSCRIPT_WORDS = 3

    fun isEcho(transcript: String, playingChunk: String): Boolean {
        val heard = normalizedTokens(transcript)
        if (heard.isEmpty()) return false
        val played = normalizedTokens(playingChunk)
        if (played.size < heard.size) return false
        for (start in 0..played.size - heard.size) {
            var matches = true
            for (offset in heard.indices) {
                if (played[start + offset] != heard[offset]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }

    /** Brief-only results must be 1-3 normalized words and share no token with the TTS chunk. */
    fun allowsBriefTranscript(transcript: String, playingChunk: String): Boolean {
        val words = normalizedTokens(transcript)
        if (words.isEmpty() || words.size > MAX_BRIEF_TRANSCRIPT_WORDS) return false
        val played = normalizedTokens(playingChunk)
        for (word in words) {
            if (played.contains(word)) return false
        }
        return true
    }

    /**
     * Lowercases, strips accent marks, folds Greek final sigma, and splits on anything that is
     * not a Unicode letter or digit. This makes EN/EL case, punctuation, and accent differences
     * comparable without stemming or fuzzy matching.
     */
    internal fun normalizedTokens(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val decomposed = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var index = 0
        while (index < decomposed.length) {
            val codePoint = decomposed.codePointAt(index)
            index += Character.charCount(codePoint)
            if (isCombiningMark(codePoint)) continue
            val normalized = if (codePoint == 'ς'.code) 'σ'.code else codePoint
            if (Character.isLetterOrDigit(normalized)) {
                current.appendCodePoint(normalized)
            } else if (current.isNotEmpty()) {
                tokens.add(current.toString())
                current.setLength(0)
            }
        }
        if (current.isNotEmpty()) tokens.add(current.toString())
        return tokens
    }

    private fun isCombiningMark(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true
        else -> false
    }
}
