package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.voice.EchoTestSignals.FRAME_MS
import com.smithofbits.voxsmith.voice.EchoTestSignals.FRAME_SAMPLES
import com.smithofbits.voxsmith.voice.EchoTestSignals.NO_REFERENCE
import com.smithofbits.voxsmith.voice.EchoTestSignals.ar1GaussianFrames
import com.smithofbits.voxsmith.voice.EchoTestSignals.ar1Noise
import com.smithofbits.voxsmith.voice.EchoTestSignals.clampShort
import com.smithofbits.voxsmith.voice.EchoTestSignals.clicks
import com.smithofbits.voxsmith.voice.EchoTestSignals.frameAt
import com.smithofbits.voxsmith.voice.EchoTestSignals.fricative
import com.smithofbits.voxsmith.voice.EchoTestSignals.gaussianNoise
import com.smithofbits.voxsmith.voice.EchoTestSignals.lowPassNoise
import com.smithofbits.voxsmith.voice.EchoTestSignals.makeEcho
import com.smithofbits.voxsmith.voice.EchoTestSignals.noisyTone
import com.smithofbits.voxsmith.voice.EchoTestSignals.pinkNoise
import com.smithofbits.voxsmith.voice.EchoTestSignals.processFrames
import com.smithofbits.voxsmith.voice.EchoTestSignals.synthReference
import com.smithofbits.voxsmith.voice.EchoTestSignals.synthVoice
import com.smithofbits.voxsmith.voice.EchoTestSignals.toFrames
import com.smithofbits.voxsmith.voice.EchoTestSignals.tone
import com.smithofbits.voxsmith.voice.EchoTestSignals.tonalHum
import com.smithofbits.voxsmith.voice.EchoTestSignals.whiteNoise
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic synthetic coverage for [EchoGate]; no device or wall-clock dependency. */
class EchoGateTest {
    @Test
    fun nonSpeechNeverTriggers() {
        val cases = listOf(
            "silence" to ShortArray(100 * FRAME_SAMPLES),
            "white noise" to whiteNoise(120, 600.0, seed = 2),
            "loud noise" to whiteNoise(120, 3_000.0, seed = 3),
            "clicks" to clicks(100, intArrayOf(37, 500, 1_200, 2_500, 3_071)),
            "50 Hz hum" to tonalHum(120, 9_000.0, 50.0),
            "60 Hz hum" to tonalHum(120, 9_000.0, 60.0),
            "600 Hz tone" to tone(100, 600.0, 9_000.0),
            "1 kHz tone" to tone(100, 1_000.0, 9_000.0),
            "harmonic hum" to tone(
                100, 300.0, 9_000.0, harmonics = doubleArrayOf(1.0, 0.5, 0.3, 0.2)
            ),
        )
        for ((name, samples) in cases) {
            val gate = EchoGate()
            assertEquals(name, -1, processFrames(gate, toFrames(samples), NO_REFERENCE, null))
            assertEquals(0, gate.onsetFrames)
            assertFalse(gate.echo)
        }
    }

    @Test
    fun noisySteadyTonesNeverTriggerOrContinue() {
        val frequencies = doubleArrayOf(250.0, 450.0, 900.0, 1_200.0, 2_400.0, 3_500.0)
        val frameCount = 60
        val reference = whiteNoise(frameCount, 5_000.0, seed = 99)
        val referenceEnds = IntArray(frameCount) { (it + 1) * FRAME_SAMPLES }
        for (frequency in frequencies) {
            val frames = toFrames(noisyTone(frameCount, frequency))
            assertEquals(
                "tone $frequency triggered",
                -1,
                processFrames(EchoGate(), frames, NO_REFERENCE, null),
            )
            val contGate = EchoGate()
            var continued = 0
            for (frame in frames) {
                if (contGate.voiceContinues(frame)) continued++
            }
            assertEquals("tone $frequency continued", 0, continued)
            val shortFrames = frames.copyOfRange(0, 20)
            assertEquals(
                "tone $frequency with unrelated reference",
                -1,
                processFrames(EchoGate(), shortFrames, reference, referenceEnds),
            )
        }
    }

    @Test
    fun shortPhrasesTriggerAtTargetEvidenceAndBurstsDoNot() {
        val briefGate = EchoGate()
        val brief = toFrames(synthVoice(5, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        assertEquals(-1, processFrames(briefGate, brief, NO_REFERENCE, null))
        assertEquals(0, briefGate.onsetFrames)

        val burstFrames = toFrames(synthVoice(15, 6_000.0, 130.0, 200.0, seed = 4, fadeMs = 2))
        val silence = ShortArray(FRAME_SAMPLES)
        val burstGate = EchoGate()
        repeat(4) {
            for (i in 0 until 5) assertFalse(burstGate.process(burstFrames[i], NO_REFERENCE, 0))
            repeat(3) { assertFalse(burstGate.process(silence, NO_REFERENCE, 0)) }
        }
        assertEquals(0, burstGate.onsetFrames)
        assertEquals(5, processFrames(burstGate, burstFrames, NO_REFERENCE, null))
        assertEquals(6, burstGate.onsetFrames)

        for (frameCount in intArrayOf(8, 9)) {
            val gate = EchoGate()
            val frames = toFrames(synthVoice(frameCount, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
            var trigger = -1
            for (i in frames.indices) {
                if (gate.process(frames[i], NO_REFERENCE, 0)) {
                    trigger = i
                    break
                }
            }
            assertEquals("${frameCount * FRAME_MS} ms phrase", 5, trigger)
            assertEquals(6, gate.onsetFrames)
            assertTrue(gate.onsetFrames * FRAME_MS in 120..220)
            for (i in trigger + 1 until frames.size) {
                assertFalse(gate.process(frames[i], NO_REFERENCE, 0))
            }
        }
    }

    @Test
    fun quietLoudAndNoiseAdaptiveVoicesTrigger() {
        for ((name, amplitude) in listOf("quiet" to 80.0, "loud" to 18_000.0)) {
            val gate = EchoGate()
            val frames = toFrames(synthVoice(15, amplitude, 130.0, 200.0, seed = 3, fadeMs = 2))
            assertEquals(name, 5, processFrames(gate, frames, NO_REFERENCE, null))
            assertEquals(6, gate.onsetFrames)
        }

        val noise = toFrames(whiteNoise(80, 400.0, seed = 2))
        val noisyGate = EchoGate()
        assertEquals(-1, processFrames(noisyGate, noise, NO_REFERENCE, null))
        val noisySpeech = toFrames(synthVoice(15, 320.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        assertEquals(5, processFrames(noisyGate, noisySpeech, NO_REFERENCE, null))
        assertEquals(6, noisyGate.onsetFrames)

        val quietGate = EchoGate()
        processFrames(quietGate, noise, NO_REFERENCE, null)
        val tooQuiet = toFrames(synthVoice(15, 140.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        assertEquals(-1, processFrames(quietGate, tooQuiet, NO_REFERENCE, null))
    }

    @Test
    fun continuousSpeechLatchesAndClearResets() {
        val gate = EchoGate()
        val frames = toFrames(synthVoice(80, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        val triggers = frames.indices.filter { gate.process(frames[it], NO_REFERENCE, 0) }
        assertEquals(listOf(5), triggers)
        assertEquals(6, gate.onsetFrames)

        gate.clear()
        assertEquals(0, gate.onsetFrames)
        assertFalse(gate.echo)
        val second = toFrames(synthVoice(20, 6_000.0, 150.0, 230.0, seed = 9, fadeMs = 2))
        assertEquals(5, processFrames(gate, second, NO_REFERENCE, null))
        assertEquals(6, gate.onsetFrames)

        gate.clear()
        val third = toFrames(synthVoice(20, 400.0, 140.0, 210.0, seed = 12, fadeMs = 2))
        assertEquals(5, processFrames(gate, third, NO_REFERENCE, null))
        assertEquals(6, gate.onsetFrames)
        gate.clear()
        assertEquals(0, gate.onsetFrames)
        assertFalse(gate.echo)
    }

    @Test
    fun assistantEchoVariantsNeverTrigger() {
        val reference = synthReference(150)
        val referenceSnapshot = reference.copyOf()
        val frames = 90
        val gains = DoubleArray(frames) { i -> 0.22 + 0.05 * (i % 5) + 0.05 * sin(i * 0.7) }
        val clip = makeEcho(
            reference, frames, lagSamples = 37, gains = gains, noiseAmplitude = 150.0,
            extraPaths = listOf(737 to 0.45), seed = 42,
        )

        val gate = EchoGate()
        var echoFrames = 0
        for (i in 0 until frames) {
            val snapshot = clip.frames[i].copyOf()
            assertFalse(gate.process(clip.frames[i], reference, clip.ends[i]))
            assertArrayEquals("mic frame $i", snapshot, clip.frames[i])
            if (gate.echo) echoFrames++
        }
        assertEquals(0, gate.onsetFrames)
        assertTrue("echo frames $echoFrames/$frames", echoFrames >= frames * 3 / 4)
        assertArrayEquals("reference", referenceSnapshot, reference)

        assertFalse(gate.process(ShortArray(FRAME_SAMPLES), reference, clip.ends.last()))
        assertFalse(gate.echo)
    }

    @Test
    fun invertedPolarityEchoIsMasked() {
        val reference = synthReference(60)
        val frames = 30
        val clip = makeEcho(
            reference, frames, lagSamples = 37, gains = DoubleArray(frames) { -0.4 },
            noiseAmplitude = 60.0, seed = 13,
        )

        val gate = EchoGate()
        var echoFrames = 0
        for (i in 0 until frames) {
            assertFalse(gate.process(clip.frames[i], reference, clip.ends[i]))
            if (gate.echo) echoFrames++
        }
        assertEquals(0, gate.onsetFrames)
        assertTrue("inverted echo $echoFrames/$frames", echoFrames >= frames * 3 / 4)
    }

    @Test
    fun echoWindowCoversPastFutureAndSmallHeads() {
        val reference = synthReference(150)
        // Past lags 0/37/4800/6400 (+300/+400 ms); -960 (-60 ms future) starts with head 80.
        val cases = listOf(0 to 0, 37 to 0, 4_800 to 0, 6_400 to 0, -960 to -240)
        for ((lagSamples, headOffset) in cases) {
            val frames = 50
            val clip = makeEcho(
                reference, frames, lagSamples = lagSamples,
                gains = DoubleArray(frames) { i -> 0.2 + 0.05 * (i % 4) },
                noiseAmplitude = 60.0, seed = 7, headOffset = headOffset,
            )
            val gate = EchoGate()
            var triggers = 0
            var echoes = 0
            for (i in 0 until frames) {
                if (gate.process(clip.frames[i], reference, clip.ends[i])) triggers++
                if (gate.echo) echoes++
            }
            assertEquals("lag $lagSamples", 0, triggers)
            assertTrue("lag $lagSamples echoes $echoes/$frames", echoes >= frames / 2)
            val probe = EchoGate()
            assertTrue(
                "lag $lagSamples standalone check",
                probe.isPlaybackEcho(clip.frames.last(), reference, clip.ends.last()),
            )
            assertFalse(probe.echo)
            assertEquals(0, probe.onsetFrames)
        }
        val noiseProbe = EchoGate()
        assertFalse(
            noiseProbe.isPlaybackEcho(
                frameAt(whiteNoise(1, 500.0, seed = 4), 0),
                reference,
                8_000,
            )
        )
        assertFalse(noiseProbe.echo)
    }

    @Test
    fun referenceEndEdgesAreSafe() {
        val reference = synthReference(25)
        val frames = 8
        val clip = makeEcho(
            reference, frames, lagSamples = 37, gains = DoubleArray(frames) { 0.35 },
            noiseAmplitude = 80.0, seed = 11, headOffset = reference.size + 200,
        )
        assertTrue(clip.ends.all { it == reference.size + 80 })

        val tailGate = EchoGate()
        var echoes = 0
        for (i in 0 until frames) {
            assertFalse(tailGate.process(clip.frames[i], reference, clip.ends[i]))
            if (tailGate.echo) echoes++
        }
        assertTrue("tail echoes $echoes/$frames", echoes >= frames / 2)

        val shortReference = ShortArray(100) { i -> ((i * 37) % 2_001 - 1_000).toShort() }
        val noise = frameAt(whiteNoise(1, 500.0, seed = 4), 0)
        val heads = intArrayOf(
            Int.MIN_VALUE, -5_000, -1, 0, 100, 319, 320,
            shortReference.size, reference.size, reference.size + 80, Int.MAX_VALUE,
        )
        for (head in heads) {
            assertFalse(EchoGate().process(noise, shortReference, head))
            assertFalse(EchoGate().process(noise, reference, head))
            val emptyGate = EchoGate()
            assertFalse(emptyGate.process(noise, NO_REFERENCE, head))
            assertFalse(emptyGate.echo)
        }
    }

    @Test
    fun doubleTalkWithIndependentUserStillTriggers() {
        val reference = synthReference(150)
        val frames = 80
        val gains = DoubleArray(frames) { i ->
            0.5 * (0.25 + 0.002 * (i % 7) + 0.1 * sin(i * 0.7))
        }
        val clip = makeEcho(
            reference, frames, lagSamples = 37, gains = gains,
            noiseAmplitude = 100.0, seed = 42,
        )
        val user = synthVoice(80, 9_000.0, 180.0, 240.0, seed = 21, fadeMs = 2)
        val gate = EchoGate()
        var trigger = -1
        var echoFrames = 0
        for (f in 0 until frames) {
            val mic = clip.frames[f].copyOf()
            if (f >= 20) {
                for (i in 0 until FRAME_SAMPLES) {
                    mic[i] = clampShort(
                        mic[i].toDouble() + 0.5 * user[f * FRAME_SAMPLES + i].toDouble()
                    )
                }
            }
            if (gate.process(mic, reference, clip.ends[f])) {
                trigger = f
                break
            }
            if (f >= 20 && gate.echo) echoFrames++
        }
        assertTrue("trigger $trigger", trigger in 20..40)
        assertEquals(6, gate.onsetFrames)
        assertFalse(gate.echo)
        assertTrue("echo frames during double-talk: $echoFrames", echoFrames <= 2)
    }

    @Test
    fun voiceContinuesAcceptsWeakOrFricativeFrame() {
        val noise = toFrames(whiteNoise(80, 400.0, seed = 2))
        val gate = EchoGate()
        assertEquals(-1, processFrames(gate, noise, NO_REFERENCE, null))
        for (i in 0 until 8) assertFalse(gate.voiceContinues(noise[i]))
        assertFalse(gate.voiceContinues(ShortArray(FRAME_SAMPLES)))
        assertEquals(0, gate.onsetFrames)
        assertFalse(gate.echo)

        // 240 RMS: above the 1.8x continuation floor, below the 3x main trigger floor.
        val weakVoice = synthVoice(15, 240.0, 130.0, 200.0, seed = 3, fadeMs = 2)
        assertTrue(gate.voiceContinues(frameAt(weakVoice, 5)))
        val mainGate = EchoGate()
        processFrames(mainGate, noise, NO_REFERENCE, null)
        assertEquals(-1, processFrames(mainGate, toFrames(weakVoice), NO_REFERENCE, null))

        // The calibrated floor survives a trigger, so room noise stays rejected afterwards.
        val pauseGate = EchoGate()
        processFrames(pauseGate, noise, NO_REFERENCE, null)
        val loud = toFrames(synthVoice(15, 500.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        assertEquals(5, processFrames(pauseGate, loud, NO_REFERENCE, null))
        for (i in 0 until 4) assertFalse(pauseGate.voiceContinues(noise[i]))
        assertTrue(pauseGate.voiceContinues(frameAt(weakVoice, 5)))
        assertEquals(6, pauseGate.onsetFrames)

        val fricativeFrame = frameAt(fricative(5, 2_500.0, seed = 17), 2)
        assertTrue(gate.voiceContinues(fricativeFrame))
        val cleanGate = EchoGate()
        val quietVoice = synthVoice(15, 120.0, 130.0, 200.0, seed = 3, fadeMs = 2)
        assertTrue(cleanGate.voiceContinues(frameAt(quietVoice, 5)))
        assertTrue(cleanGate.voiceContinues(fricativeFrame))
        assertFalse(cleanGate.voiceContinues(ShortArray(FRAME_SAMPLES)))
        assertFalse(cleanGate.voiceContinues(frameAt(clicks(1, intArrayOf(160)), 0)))
        assertFalse(cleanGate.voiceContinues(frameAt(tone(1, 600.0, 8_000.0), 0)))
        assertFalse(cleanGate.voiceContinues(frameAt(tone(1, 5_000.0, 8_000.0), 0)))
        assertEquals(0, gate.onsetFrames)
        assertFalse(gate.echo)
        assertEquals(0, cleanGate.onsetFrames)
        assertFalse(cleanGate.echo)
    }

    @Test
    fun slidingEvidenceToleratesSingleGapAndReportsFullSpan() {
        val gate = EchoGate()
        val phrase = toFrames(synthVoice(8, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        val silence = ShortArray(FRAME_SAMPLES)
        for (i in 0 until 3) assertFalse(gate.process(phrase[i], NO_REFERENCE, 0))
        assertFalse(gate.process(silence, NO_REFERENCE, 0))
        assertFalse(gate.process(phrase[3], NO_REFERENCE, 0))
        assertFalse(gate.process(phrase[4], NO_REFERENCE, 0))
        assertTrue(gate.process(phrase[5], NO_REFERENCE, 0))
        assertEquals(7, gate.onsetFrames)
    }

    @Test
    fun calibratedFloorStillRejectsAr1Noise() {
        val gate = EchoGate()
        for (frame in toFrames(gaussianNoise(8, 20.0, seed = 5))) {
            assertFalse(gate.process(frame, NO_REFERENCE, 0))
        }
        var accepted = 0
        for (frame in toFrames(ar1Noise(100, 4_000.0, seed = 9))) {
            if (gate.voiceContinues(frame)) accepted++
        }
        assertEquals(0, accepted)
        val weakVoice = frameAt(synthVoice(15, 240.0, 130.0, 200.0, seed = 3, fadeMs = 2), 5)
        assertTrue(gate.voiceContinues(weakVoice))
    }

    @Test
    fun heavilyColoredAr1GaussianNoiseNeverTriggersOrContinues() {
        val colors = doubleArrayOf(0.90, 0.95, 0.98)
        val seeds = longArrayOf(2L, 17L, 41L)
        for (color in colors) {
            for (seed in seeds) {
                val gate = EchoGate()
                for (frame in ar1GaussianFrames(80, color, seed)) {
                    assertFalse("startup color $color seed $seed", gate.process(frame, NO_REFERENCE, 0))
                }
                assertEquals(0, gate.onsetFrames)
            }
        }

        val reference = whiteNoise(90, 7_000.0, seed = 31)
        val clip = makeEcho(
            reference, 60, lagSamples = 37, gains = DoubleArray(60) { 0.2 },
            noiseAmplitude = 50.0, seed = 42,
        )
        val maskedGate = EchoGate()
        var masked = 0
        for (i in 0 until 60) {
            assertFalse(maskedGate.process(clip.frames[i], reference, clip.ends[i]))
            if (maskedGate.echo) masked++
        }
        assertTrue("masked echoes $masked/60", masked >= 50)
        val echoBefore = maskedGate.echo

        for (color in colors) {
            for (seed in seeds) {
                var accepted = 0
                var quietRun = 0
                var maxQuietRun = 0
                for (frame in ar1GaussianFrames(100, color, seed)) {
                    if (maskedGate.voiceContinues(frame)) {
                        accepted++
                        quietRun = 0
                    } else {
                        quietRun++
                        if (quietRun > maxQuietRun) maxQuietRun = quietRun
                    }
                }
                assertEquals("continuation color $color seed $seed", 0, accepted)
                assertTrue("endpoint quiet run color $color seed $seed", maxQuietRun >= 45)
            }
        }
        assertEquals(0, maskedGate.onsetFrames)
        assertEquals(echoBefore, maskedGate.echo)
    }

    @Test
    fun maskedEchoAndUncalibratedNoiseNeverContinue() {
        val reference = whiteNoise(150, 7_000.0, seed = 31)
        val echoCount = 60
        val clip = makeEcho(
            reference, echoCount, lagSamples = 37, gains = DoubleArray(echoCount) { 0.2 },
            noiseAmplitude = 50.0, seed = 42,
        )
        val gate = EchoGate()
        var masked = 0
        for (i in 0 until echoCount) {
            assertFalse(gate.process(clip.frames[i], reference, clip.ends[i]))
            if (gate.echo) masked++
        }
        assertTrue("masked echoes $masked/$echoCount", masked >= 55)

        val quietFrames = 45
        val sources = listOf(
            "silence" to ShortArray(quietFrames * FRAME_SAMPLES),
            "white" to whiteNoise(quietFrames, 500.0, seed = 2),
            "gaussian 20" to gaussianNoise(quietFrames, 20.0, seed = 1),
            "gaussian 50" to gaussianNoise(quietFrames, 50.0, seed = 1),
            "gaussian 100" to gaussianNoise(quietFrames, 100.0, seed = 1),
            "gaussian 200" to gaussianNoise(quietFrames, 200.0, seed = 1),
            "pink" to pinkNoise(quietFrames, 500.0, seed = 3),
            "low-pass" to lowPassNoise(quietFrames, 500.0, seed = 3),
        )
        for ((name, samples) in sources) {
            val frames = toFrames(samples)
            assertEquals(quietFrames, frames.size)
            for (frame in frames) {
                assertFalse("$name false continuation", gate.voiceContinues(frame))
            }
        }
        assertEquals(0, gate.onsetFrames)

        val quietVoice = frameAt(synthVoice(15, 120.0, 130.0, 200.0, seed = 3, fadeMs = 2), 5)
        assertTrue("synthetic user candidate", gate.voiceContinues(quietVoice))
        assertTrue("synthetic fricative candidate", gate.voiceContinues(frameAt(fricative(5, 2_500.0, seed = 17), 2)))
        val user = toFrames(synthVoice(15, 600.0, 130.0, 200.0, seed = 7, fadeMs = 2))
        assertEquals(5, processFrames(gate, user, NO_REFERENCE, null))
    }

    @Test
    fun onsetAndEchoTrackLatestProcessFrame() {
        val gate = EchoGate()
        assertEquals(0, gate.onsetFrames)
        assertFalse(gate.echo)

        val reference = synthReference(30)
        val clip = makeEcho(
            reference, 3, lagSamples = 37, gains = doubleArrayOf(0.4),
            noiseAmplitude = 50.0, seed = 5,
        )
        for (i in 0 until 3) {
            assertFalse(gate.process(clip.frames[i], reference, clip.ends[i]))
            assertTrue(gate.echo)
            assertEquals(0, gate.onsetFrames)
        }
        assertFalse(gate.process(ShortArray(FRAME_SAMPLES), reference, clip.ends[2]))
        assertFalse(gate.echo)

        // Standalone echo checks leave in-progress evidence, latch, and metrics untouched.
        val evidenceGate = EchoGate()
        val phrase = toFrames(synthVoice(10, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        for (i in 0 until 4) assertFalse(evidenceGate.process(phrase[i], NO_REFERENCE, 0))
        assertTrue(evidenceGate.isPlaybackEcho(clip.frames[1], reference, clip.ends[1]))
        assertFalse(evidenceGate.echo)
        assertEquals(0, evidenceGate.onsetFrames)
        assertFalse(evidenceGate.process(phrase[4], NO_REFERENCE, 0))
        assertTrue(evidenceGate.process(phrase[5], NO_REFERENCE, 0))
        assertEquals(6, evidenceGate.onsetFrames)

        gate.clear()
        val frames = toFrames(synthVoice(10, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        for (i in 0 until 5) {
            assertFalse(gate.process(frames[i], NO_REFERENCE, 0))
            assertFalse(gate.echo)
            assertEquals(0, gate.onsetFrames)
        }
        assertTrue(gate.process(frames[5], NO_REFERENCE, 0))
        assertEquals(6, gate.onsetFrames)
        assertFalse(gate.echo)
        assertFalse(gate.process(frames[6], NO_REFERENCE, 0))
        assertEquals(6, gate.onsetFrames)

        val continuing = frameAt(synthVoice(15, 300.0, 130.0, 200.0, seed = 3, fadeMs = 2), 5)
        assertTrue(gate.voiceContinues(continuing))
        assertEquals(6, gate.onsetFrames)
        assertFalse(gate.echo)
        gate.clear()
        assertEquals(0, gate.onsetFrames)
        assertFalse(gate.echo)

        var rejected = false
        try {
            gate.process(ShortArray(FRAME_SAMPLES - 1), NO_REFERENCE, 0)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        rejected = false
        try {
            gate.voiceContinues(ShortArray(FRAME_SAMPLES + 1))
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        rejected = false
        try {
            gate.isPlaybackEcho(ShortArray(FRAME_SAMPLES + 1), reference, 0)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun longRunRepeatsCleanly() {
        val reference = synthReference(150)
        val echo = makeEcho(
            reference, 12, lagSamples = 4_500,
            gains = DoubleArray(12) { i -> 0.3 + 0.03 * (i % 4) },
            noiseAmplitude = 80.0, seed = 8, headOffset = 4_000,
        )
        val noise = toFrames(whiteNoise(8, 400.0, seed = 2))
        val shortFrames = toFrames(synthVoice(4, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))
        val longFrames = toFrames(synthVoice(8, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2))

        val gate = EchoGate()
        var triggers = 0
        var echoFrames = 0
        repeat(60) { cycle ->
            for (i in 0 until 12) {
                assertFalse(gate.process(echo.frames[i], reference, echo.ends[i]))
                if (gate.echo) echoFrames++
            }
            for (i in 0 until 4) assertFalse(gate.process(shortFrames[i], NO_REFERENCE, 0))
            for (i in 0 until 8) assertFalse(gate.process(noise[i], NO_REFERENCE, 0))
            for (i in 0 until 8) {
                val triggered = gate.process(longFrames[i], NO_REFERENCE, 0)
                if (i == 5) {
                    assertTrue("cycle $cycle", triggered)
                    assertEquals(6, gate.onsetFrames)
                    triggers++
                } else {
                    assertFalse("cycle $cycle frame $i", triggered)
                }
            }
            gate.clear()
            assertEquals(0, gate.onsetFrames)
            assertFalse(gate.echo)
        }
        assertEquals(60, triggers)
        assertTrue("echo frames $echoFrames", echoFrames >= 60 * 8)
    }
}

/** Shared deterministic synthetic signals and helpers for [EchoGateTest] and its benchmark. */
internal object EchoTestSignals {
    const val SAMPLE_RATE = 16_000.0
    const val FRAME_SAMPLES = 320
    const val FRAME_MS = 20
    val NO_REFERENCE = ShortArray(0)

    class Clip(val frames: Array<ShortArray>, val ends: IntArray)

    private class TestRandom(seed: Int) {
        private var state = if (seed == 0) 0x1234567 else seed

        fun nextSigned(): Double {
            state = state * 1_664_525 + 1_013_904_223
            val bits = (state ushr 8) and 0xFFFFFF
            return (bits / 16_777_216.0) * 2.0 - 1.0
        }
    }

    fun clampShort(value: Double): Short = when {
        value >= Short.MAX_VALUE.toDouble() -> Short.MAX_VALUE
        value <= Short.MIN_VALUE.toDouble() -> Short.MIN_VALUE
        else -> value.roundToInt().toShort()
    }

    fun synthVoice(
        frames: Int,
        amplitude: Double,
        f0Start: Double = 120.0,
        f0End: Double = 180.0,
        seed: Int = 1,
        fadeMs: Int = 6,
        syllableHz: Double = 0.0,
        noiseRatio: Double = 0.01,
    ): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        val raw = DoubleArray(count)
        var phase = 0.0
        var i = 0
        while (i < count) {
            val t = i.toDouble() / count
            val f0 = f0Start + (f0End - f0Start) * t +
                3.0 * sin(2.0 * PI * 4.5 * i / SAMPLE_RATE)
            phase += 2.0 * PI * f0 / SAMPLE_RATE
            var value = 0.0
            var harmonic = 1
            while (harmonic <= 27) {
                val harmonicHz = harmonic * f0
                if (harmonicHz > 3_800.0) break
                val first = (harmonicHz - 600.0) / 180.0
                val second = (harmonicHz - 1_300.0) / 250.0
                val third = (harmonicHz - 2_500.0) / 350.0
                var weight = exp(-0.5 * first * first) +
                    0.7 * exp(-0.5 * second * second) +
                    0.45 * exp(-0.5 * third * third)
                weight *= 1.0 / harmonic.toDouble().pow(0.6)
                if (weight != 0.0) value += weight * sin(harmonic * phase)
                harmonic++
            }
            if (syllableHz > 0.0) {
                val syllable = sin(2.0 * PI * syllableHz * i / SAMPLE_RATE - PI / 2.0)
                value *= 0.65 + 0.35 * syllable * syllable
            }
            raw[i] = value
            i++
        }

        var squareSum = 0.0
        i = 0
        while (i < count) {
            squareSum += raw[i] * raw[i]
            i++
        }
        val rms = if (count > 0) sqrt(squareSum / count).let { if (it == 0.0) 1.0 else it } else 1.0
        val fadeSamples = fadeMs * 16_000 / 1_000
        val out = ShortArray(count)
        i = 0
        while (i < count) {
            var envelope = 1.0
            if (fadeSamples > 0 && i < fadeSamples) {
                envelope = minOf(envelope, i.toDouble() / fadeSamples)
            }
            if (fadeSamples > 0 && i >= count - fadeSamples) {
                envelope = minOf(envelope, (count - 1 - i).toDouble() / fadeSamples)
            }
            val sample = raw[i] / rms * amplitude * envelope +
                rng.nextSigned() * amplitude * noiseRatio
            out[i] = clampShort(sample)
            i++
        }
        return out
    }

    fun synthReference(frames: Int = 150): ShortArray {
        val count = frames * FRAME_SAMPLES
        val voiced = synthVoice(
            frames = frames, amplitude = 7_000.0, f0Start = 110.0, f0End = 190.0,
            seed = 11, syllableHz = 3.2,
        )
        val out = ShortArray(count)
        var i = 0
        while (i < count) {
            val t = i / SAMPLE_RATE
            val modulation = sin(2.0 * PI * 2.7 * t + 0.3)
            var envelope = 0.55 + 0.45 * modulation * modulation
            if (t % 0.8 > 0.72) envelope *= 0.05
            out[i] = clampShort(voiced[i].toDouble() * envelope)
            i++
        }
        return out
    }

    fun whiteNoise(frames: Int, amplitude: Double, seed: Int = 2): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        return ShortArray(count) { clampShort(rng.nextSigned() * amplitude) }
    }

    fun gaussianNoise(frames: Int, standardDeviation: Double, seed: Int = 1): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        return ShortArray(count) {
            var sum = 0.0
            var k = 0
            while (k < 12) {
                sum += rng.nextSigned()
                k++
            }
            clampShort(sum * 0.5 * standardDeviation)
        }
    }

    fun ar1Noise(
        frames: Int,
        amplitude: Double,
        rho: Double = 0.75,
        seed: Int = 9,
    ): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        var state = 0.0
        return ShortArray(count) {
            var sum = 0.0
            var k = 0
            while (k < 12) {
                sum += rng.nextSigned()
                k++
            }
            state = rho * state + (1.0 - rho) * (sum * 0.5)
            clampShort(state * amplitude)
        }
    }

    fun ar1GaussianFrames(
        frames: Int,
        color: Double,
        seed: Long,
        standardDeviation: Double = 100.0,
    ): Array<ShortArray> {
        val rng = java.util.Random(seed)
        val out = Array(frames) { ShortArray(FRAME_SAMPLES) }
        var colored = 0.0
        for (frameIndex in 0 until frames) {
            val frame = out[frameIndex]
            for (i in 0 until FRAME_SAMPLES) {
                colored = standardDeviation * rng.nextGaussian() + color * colored
                frame[i] = colored.toInt().toShort()
            }
        }
        return out
    }

    fun pinkNoise(frames: Int, amplitude: Double, seed: Int = 3): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        var b0 = 0.0
        var b1 = 0.0
        var b2 = 0.0
        var b3 = 0.0
        var b4 = 0.0
        var b5 = 0.0
        var b6 = 0.0
        return ShortArray(count) {
            val w = rng.nextSigned()
            b0 = 0.99886 * b0 + w * 0.0555179
            b1 = 0.99332 * b1 + w * 0.0750759
            b2 = 0.96900 * b2 + w * 0.1538520
            b3 = 0.86650 * b3 + w * 0.3104856
            b4 = 0.55000 * b4 + w * 0.5329522
            b5 = -0.7616 * b5 - w * 0.0168980
            val value = (b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362) * 0.11
            b6 = w * 0.115926
            clampShort(value * amplitude)
        }
    }

    fun lowPassNoise(
        frames: Int,
        amplitude: Double,
        seed: Int = 3,
        smoothing: Double = 0.2,
    ): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        var state = 0.0
        return ShortArray(count) {
            val x = rng.nextSigned() * amplitude
            state += smoothing * (x - state)
            clampShort(state)
        }
    }

    fun noisyTone(
        frames: Int,
        frequency: Double,
        amplitude: Double = 1_600.0,
        noiseStandardDeviation: Double = 300.0,
        seed: Int = 31,
    ): ShortArray {
        val noise = gaussianNoise(frames, noiseStandardDeviation, seed)
        return ShortArray(frames * FRAME_SAMPLES) { i ->
            val tone = amplitude * sin(2.0 * PI * frequency * i / SAMPLE_RATE)
            clampShort(tone + noise[i].toDouble())
        }
    }

    fun tonalHum(frames: Int, amplitude: Double, baseHz: Double = 60.0): ShortArray {
        val count = frames * FRAME_SAMPLES
        return ShortArray(count) { i ->
            val t = i / SAMPLE_RATE
            val value =
                0.6 * sin(2.0 * PI * baseHz * t) +
                    0.3 * sin(2.0 * PI * 2.0 * baseHz * t + 0.7) +
                    0.2 * sin(2.0 * PI * 3.0 * baseHz * t + 1.2) +
                    0.1 * sin(2.0 * PI * 4.0 * baseHz * t + 0.4) +
                    0.06 * sin(2.0 * PI * 5.0 * baseHz * t + 1.9)
            clampShort(value / 1.1 * amplitude)
        }
    }

    fun tone(
        frames: Int,
        frequency: Double,
        amplitude: Double = 8_000.0,
        harmonics: DoubleArray = doubleArrayOf(1.0),
        noise: Double = 0.0,
        seed: Int = 5,
    ): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        val harmonicSum = harmonics.sum()
        return ShortArray(count) { i ->
            val t = i / SAMPLE_RATE
            var value = 0.0
            for (k in harmonics.indices) {
                value += harmonics[k] * sin(2.0 * PI * (k + 1) * frequency * t + 0.3 * k)
            }
            clampShort(value / harmonicSum * amplitude + rng.nextSigned() * noise)
        }
    }

    fun clicks(frames: Int, positions: IntArray, amplitude: Int = 28_000): ShortArray {
        val out = ShortArray(frames * FRAME_SAMPLES)
        for (position in positions) {
            if (position in out.indices) {
                out[position] = amplitude.toShort()
                if (position + 1 < out.size) out[position + 1] = (-(amplitude / 2)).toShort()
            }
        }
        return out
    }

    fun fricative(
        frames: Int,
        amplitude: Double,
        seed: Int = 17,
        centerHz: Double = 5_200.0,
        q: Double = 2.2,
    ): ShortArray {
        val count = frames * FRAME_SAMPLES
        val rng = TestRandom(seed)
        val raw = DoubleArray(count)
        val w0 = 2.0 * PI * centerHz / SAMPLE_RATE
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        val b0 = alpha / a0
        val b2 = -alpha / a0
        val a1 = -2.0 * cos(w0) / a0
        val a2 = (1.0 - alpha) / a0
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        var i = 0
        while (i < count) {
            val x = rng.nextSigned()
            val y = b0 * x + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            raw[i] = y
            i++
        }
        var peak = 0.0
        i = 0
        while (i < count) {
            peak = maxOf(peak, abs(raw[i]))
            i++
        }
        if (peak == 0.0) peak = 1.0
        return ShortArray(count) { i -> clampShort(raw[i] / peak * amplitude) }
    }

    fun makeEcho(
        reference: ShortArray,
        frames: Int,
        lagSamples: Int,
        gains: DoubleArray,
        noiseAmplitude: Double = 0.0,
        extraPaths: List<Pair<Int, Double>> = emptyList(),
        seed: Int = 42,
        headOffset: Int = 0,
    ): Clip {
        val rng = TestRandom(seed)
        val referenceLength = reference.size
        val out = Array(frames) { ShortArray(FRAME_SAMPLES) }
        val ends = IntArray(frames)
        for (frameIndex in 0 until frames) {
            val head = minOf(
                referenceLength + 80,
                headOffset + (frameIndex + 1) * FRAME_SAMPLES
            )
            ends[frameIndex] = head
            val gain = gains[frameIndex % gains.size]
            val frame = out[frameIndex]
            for (i in 0 until FRAME_SAMPLES) {
                var value = 0.0
                val index = head - FRAME_SAMPLES - lagSamples + i
                if (index in 0 until referenceLength) {
                    value += gain * reference[index].toDouble()
                }
                for ((extraLag, extraGain) in extraPaths) {
                    val extraIndex = head - FRAME_SAMPLES - extraLag + i
                    if (extraIndex in 0 until referenceLength) {
                        value += gain * extraGain * reference[extraIndex].toDouble()
                    }
                }
                frame[i] = clampShort(value + rng.nextSigned() * noiseAmplitude)
            }
        }
        return Clip(out, ends)
    }

    fun frameAt(samples: ShortArray, index: Int): ShortArray =
        samples.copyOfRange(index * FRAME_SAMPLES, (index + 1) * FRAME_SAMPLES)

    fun toFrames(samples: ShortArray): Array<ShortArray> =
        Array(samples.size / FRAME_SAMPLES) { frameAt(samples, it) }

    fun processFrames(
        gate: EchoGate,
        frames: Array<ShortArray>,
        reference: ShortArray,
        referenceEnds: IntArray?,
    ): Int {
        for (i in frames.indices) {
            val end = if (referenceEnds == null) 0 else referenceEnds[i]
            if (gate.process(frames[i], reference, end)) return i
        }
        return -1
    }
}
