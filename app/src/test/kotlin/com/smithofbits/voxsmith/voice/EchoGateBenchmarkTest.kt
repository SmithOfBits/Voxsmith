package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.voice.EchoTestSignals.FRAME_SAMPLES
import com.smithofbits.voxsmith.voice.EchoTestSignals.frameAt
import com.smithofbits.voxsmith.voice.EchoTestSignals.makeEcho
import com.smithofbits.voxsmith.voice.EchoTestSignals.synthReference
import com.smithofbits.voxsmith.voice.EchoTestSignals.synthVoice
import com.smithofbits.voxsmith.voice.EchoTestSignals.whiteNoise
import java.lang.management.ManagementFactory
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Worker-thread CPU/elapsed measurement over a representative 32-frame pattern: echo-only,
 * user speech with reference active, room noise, then echo-only. Inputs and clears are fixed
 * and the trigger count is asserted deterministically; only the printed row contains timing.
 *
 * Numeric-only columns: processedFrames,cpuNanoseconds,elapsedNanoseconds,triggers.
 * cpuNanoseconds is -1 when ThreadMXBean current-thread CPU timing is unavailable.
 */
class EchoGateBenchmarkTest {
    @Test
    fun representativeWorkerThreadTimingIsNumericOnly() {
        val pattern = buildPattern()
        val cycles = 16
        val warmupCycles = 4
        val result = LongArray(4)
        var failure: Throwable? = null

        val bean = ManagementFactory.getThreadMXBean()
        val cpuSupported = bean.isThreadCpuTimeSupported && bean.isCurrentThreadCpuTimeSupported
        if (cpuSupported && !bean.isThreadCpuTimeEnabled) {
            try {
                bean.setThreadCpuTimeEnabled(true)
            } catch (_: Exception) {
                // Fall back to elapsed-only measurement below.
            }
        }
        val cpuEnabled = cpuSupported && runCatching { bean.isThreadCpuTimeEnabled }.getOrDefault(false)

        val worker = Thread({
            try {
                val warmupGate = EchoGate()
                repeat(warmupCycles) {
                    processPattern(warmupGate, pattern)
                    warmupGate.clear()
                }
                val gate = EchoGate()
                var triggers = 0L
                var processed = 0L
                val elapsedStart = System.nanoTime()
                val cpuStart = if (cpuEnabled) bean.getCurrentThreadCpuTime() else -1L
                repeat(cycles) {
                    for (i in pattern.frames.indices) {
                        if (gate.process(pattern.frames[i], pattern.reference, pattern.ends[i])) {
                            triggers++
                        }
                        processed++
                    }
                    gate.clear()
                }
                val elapsedEnd = System.nanoTime()
                val cpuEnd = if (cpuEnabled) bean.getCurrentThreadCpuTime() else -1L
                result[0] = processed
                result[1] = if (cpuEnabled && cpuStart >= 0L && cpuEnd >= cpuStart) {
                    cpuEnd - cpuStart
                } else {
                    -1L
                }
                result[2] = elapsedEnd - elapsedStart
                result[3] = triggers
            } catch (t: Throwable) {
                failure = t
            }
        }, "echo-gate-benchmark")

        worker.start()
        worker.join()
        failure?.let { throw AssertionError("EchoGate benchmark worker failed", it) }

        assertEquals((pattern.frames.size * cycles).toLong(), result[0])
        assertEquals("one pause per cycle", cycles.toLong(), result[3])
        println("${result[0]},${result[1]},${result[2]},${result[3]}")
    }

    private fun processPattern(gate: EchoGate, pattern: BenchmarkPattern) {
        for (i in pattern.frames.indices) {
            gate.process(pattern.frames[i], pattern.reference, pattern.ends[i])
        }
    }
}

private class BenchmarkPattern(
    val frames: Array<ShortArray>,
    val ends: IntArray,
    val reference: ShortArray,
)

private fun buildPattern(): BenchmarkPattern {
    val reference = synthReference(150)
    val echo = makeEcho(
        reference, frames = 12, lagSamples = 37,
        gains = DoubleArray(12) { i -> 0.25 + 0.02 * (i % 5) },
        noiseAmplitude = 100.0, seed = 42, headOffset = 4_000,
    )
    val user = synthVoice(10, 6_000.0, 130.0, 200.0, seed = 3, fadeMs = 2)
    val noise = whiteNoise(5, 400.0, seed = 2)

    val frames = ArrayList<ShortArray>(32)
    val ends = ArrayList<Int>(32)
    for (i in 0 until 12) {
        frames += echo.frames[i]
        ends += echo.ends[i]
    }
    for (i in 0 until 10) {
        frames += frameAt(user, i)
        ends += 8_000 + (i + 1) * FRAME_SAMPLES
    }
    for (i in 0 until 5) {
        frames += frameAt(noise, i)
        ends += 12_000 + (i + 1) * FRAME_SAMPLES
    }
    for (i in 0 until 5) {
        frames += echo.frames[i]
        ends += echo.ends[i]
    }
    return BenchmarkPattern(frames.toTypedArray(), ends.toIntArray(), reference)
}
