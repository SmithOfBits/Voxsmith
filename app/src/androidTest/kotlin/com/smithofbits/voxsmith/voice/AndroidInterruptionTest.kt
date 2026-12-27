package com.smithofbits.voxsmith.voice

import android.app.Instrumentation
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionListener
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val FRAME_SAMPLES = 320
private const val FRAME_MS = 20L
private const val SAMPLE_RATE = 16_000
private const val PRE_ROLL_FRAMES = 10
private const val SPEECH_FRAMES = 30
private const val TRAILING_SILENCE_FRAMES = 50
private const val PRE_ROLL_PREFIX_SAMPLES = 96
private const val FADE_SAMPLES = 32
private const val PLAYBACK_SECONDS = 3
private const val MAX_METRIC_MS = 10_000L
private const val MAX_RELEASE_US = 5_000_000L
private const val METRIC_STATUS_CODE = 2
private const val SYNTHETIC_REPLY_TEXT = "Synthetic reply for interruption verification."
private const val SYNTHETIC_RECOGNITION = "Synthetic interruption request."
private const val LANGUAGE = "en-US"
private val REQUIRED_REPORT_KEYS = setOf(
    "verified_count", "detection_ms", "pause_ms", "recognition_ms", "pss_before_kib",
    "pss_during_kib", "pss_after_kib", "capture_pcm_bytes", "player_release_us",
)
private val OPTIONAL_REPORT_KEYS = setOf("cpu_ms", "monitored_ms")
/**
 * Deterministic speech-like fixture: 200 ms quiet pre-roll, 600 ms sustained modulated harmonic
 * speech, and 1 s trailing silence at 16 kHz mono. Formant harmonics, pitch glide, syllable
 * modulation, and seeded noise pass the production EchoGate while the quiet pre-roll survives
 * into the recognized buffer before the loud sustained portion.
 */
private val HARMONIC_FRAMES: List<ShortArray> = run {
    val totalFrames = PRE_ROLL_FRAMES + SPEECH_FRAMES
    val count = totalFrames * FRAME_SAMPLES
    val raw = DoubleArray(count)
    var phase = 0.0
    for (i in 0 until count) {
        val t = i.toDouble() / count
        val f0 = 130.0 + 70.0 * t + 3.0 * sin(2.0 * PI * 4.5 * i / SAMPLE_RATE)
        phase += 2.0 * PI * f0 / SAMPLE_RATE
        var value = 0.0
        var harmonic = 1
        while (harmonic <= 27) {
            val hz = harmonic * f0
            if (hz > 3_800.0) break
            val a = (hz - 600.0) / 180.0
            val b = (hz - 1_300.0) / 250.0
            val c = (hz - 2_500.0) / 350.0
            val weight = (exp(-0.5 * a * a) + 0.7 * exp(-0.5 * b * b) +
                0.45 * exp(-0.5 * c * c)) / harmonic.toDouble().pow(0.6)
            value += weight * sin(harmonic * phase)
            harmonic++
        }
        val syllable = sin(2.0 * PI * 4.0 * i / SAMPLE_RATE - PI / 2.0)
        raw[i] = value * (0.65 + 0.35 * syllable * syllable)
    }
    val rms = sqrt(raw.sumOf { it * it } / count).coerceAtLeast(1.0)
    var rng = 0x13579B
    val samples = ShortArray(count) { index ->
        rng = rng * 1_664_525 + 1_013_904_223
        val noise = ((rng ushr 8) and 0xFFFFFF) / 16_777_216.0 * 2.0 - 1.0
        val amplitude = if (index / FRAME_SAMPLES < PRE_ROLL_FRAMES) 900.0 else 18_000.0
        val fade = if (index < FADE_SAMPLES) index.toDouble() / FADE_SAMPLES else 1.0
        ((raw[index] / rms * amplitude + noise * amplitude * 0.01) * fade)
            .coerceIn(-32_768.0, 32_767.0).roundToInt().toShort()
    }
    List(totalFrames) { frame ->
        samples.copyOfRange(frame * FRAME_SAMPLES, (frame + 1) * FRAME_SAMPLES)
    }
}
private val PRE_ROLL_PREFIX: ShortArray = HARMONIC_FRAMES.first().copyOf(PRE_ROLL_PREFIX_SAMPLES)
private val SILENT_FRAME: ShortArray = ShortArray(FRAME_SAMPLES)
private fun primarySpeechStream(): List<ShortArray> = HARMONIC_FRAMES + List(TRAILING_SILENCE_FRAMES) { SILENT_FRAME }
private fun communicationAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
private fun writeSilentWav(sink: ParcelFileDescriptor, seconds: Int) {
    val dataBytes = seconds * 16_000
    val bytes = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
        .put("fmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(1.toShort())
        .putInt(8_000).putInt(16_000).putShort(2.toShort()).putShort(16.toShort())
        .put("data".toByteArray()).putInt(dataBytes).array()
    val fd = sink.fileDescriptor
    var offset = 0
    while (offset < bytes.size) {
        val written = Os.write(fd, bytes, offset, bytes.size - offset)
        if (written <= 0) error("short WAV write")
        offset += written
    }
}
private fun waitUntil(inst: Instrumentation, timeoutMs: Long, condition: () -> Boolean): Boolean {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    do {
        inst.waitForIdleSync()
        if (condition()) return true
        if (SystemClock.uptimeMillis() >= deadline) return false
        Thread.sleep(25)
    } while (true)
}
private fun isEmulator(): Boolean =
    Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") ||
        Build.FINGERPRINT.contains("generic", true) || Build.FINGERPRINT.contains("emulator", true) ||
        Build.DEVICE.contains("emu") || Build.PRODUCT.contains("sdk")
private class RecordingListener : InterruptionListener {
    override val language: String = LANGUAGE
    data class Recognized(val text: String, val detectionMs: Long, val pauseMs: Long, val recognitionMs: Long)
    @Volatile var accept: (String) -> Boolean = { true }
    val statuses = CopyOnWriteArrayList<InterruptionStatus>()
    val results = CopyOnWriteArrayList<Recognized>()
    val latestStatus = AtomicReference<InterruptionStatus?>()
    val lastActionNanos = AtomicLong(-1L)
    override fun onStatus(status: InterruptionStatus) {
        latestStatus.set(status)
        statuses.add(status)
    }
    override fun onRecognized(text: String, detectionMs: Long, pauseMs: Long, recognitionMs: Long): Boolean {
        val entry = System.nanoTime()
        results.add(Recognized(text, detectionMs, pauseMs, recognitionMs))
        return try {
            accept(text)
        } finally {
            lastActionNanos.set(System.nanoTime() - entry)
        }
    }
}
private class SyntheticCapture(
    private val manager: AudioManager,
    private val frames: List<ShortArray>,
    private val aecAvailable: Boolean,
    private val aecActive: Boolean,
    private val fixedRoute: InterruptionRoute? = null,
) : MonitorCapture {
    val openCount = AtomicInteger()
    val closeCount = AtomicInteger()
    val readCount = AtomicInteger()
    val checkRouteAfterClose = AtomicInteger()
    val readsAfterClose = AtomicInteger()
    val violations = AtomicInteger()
    val injectedRouteChanged = AtomicBoolean(false)
    val openRoute = AtomicReference<InterruptionRoute?>()
    val openDeviceId = AtomicInteger(-1)
    private val closed = AtomicBoolean(false)
    private val nextFrame = AtomicInteger(0)
    fun isClosed(): Boolean = closed.get()
    fun hasViolation(mask: Int): Boolean = (violations.get() and mask) != 0
    override fun open(): InterruptionStatus {
        openCount.incrementAndGet()
        if (Looper.myLooper() == Looper.getMainLooper()) violations.set(violations.get() or OPEN_ON_MAIN)
        val device = manager.communicationDevice
        val route = (fixedRoute ?: routeFor(device)).also { openRoute.set(it) }
        openDeviceId.set(if (fixedRoute != null) SYNTHETIC_DEVICE_ID else (device?.id ?: -1))
        return InterruptionStatus(InterruptionStage.MONITORING, route, aecAvailable, aecActive)
    }
    override fun read(frame: ShortArray): InterruptionFallback? {
        if (closed.get()) { readsAfterClose.incrementAndGet(); return InterruptionFallback.CAPTURE }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            violations.set(violations.get() or READ_ON_MAIN); return InterruptionFallback.CAPTURE
        }
        if (frame.size != FRAME_SAMPLES) {
            violations.set(violations.get() or BAD_FRAME); return InterruptionFallback.CAPTURE
        }
        try { Thread.sleep(FRAME_MS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); return InterruptionFallback.CAPTURE
        }
        if (closed.get()) { frame.fill(0.toShort()); return null }
        val source = frames.getOrNull(nextFrame.getAndIncrement())
        if (source == null) frame.fill(0.toShort()) else System.arraycopy(source, 0, frame, 0, FRAME_SAMPLES)
        readCount.incrementAndGet()
        return null
    }
    // Post-close checks still compare the actual route so a route change during suspended
    // recognition invalidates the delayed result.
    override fun checkRoute(): InterruptionFallback? {
        if (closed.get()) checkRouteAfterClose.incrementAndGet()
        if (injectedRouteChanged.get()) return InterruptionFallback.ROUTE
        val expected = openRoute.get() ?: return InterruptionFallback.ROUTE
        if (!isSupported(expected)) return InterruptionFallback.UNSUPPORTED
        if (fixedRoute != null) return null
        val device = manager.communicationDevice
        val actual = routeFor(device)
        if (device == null || actual == null) return InterruptionFallback.ROUTE
        if (!isSupported(actual)) return InterruptionFallback.UNSUPPORTED
        return if (device.id == openDeviceId.get() && actual == expected) null else InterruptionFallback.ROUTE
    }
    override fun close() { closed.set(true); closeCount.incrementAndGet() }
    private fun isSupported(route: InterruptionRoute): Boolean =
        route == InterruptionRoute.EARPIECE || route == InterruptionRoute.SPEAKER ||
            route == InterruptionRoute.BLUETOOTH_SCO || route == InterruptionRoute.BLUETOOTH_LE
    private fun routeFor(device: AudioDeviceInfo?): InterruptionRoute? = when (device?.type) {
        null -> null
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> InterruptionRoute.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> InterruptionRoute.SPEAKER
        else -> InterruptionRoute.OTHER
    }
    companion object {
        const val OPEN_ON_MAIN = 1
        const val READ_ON_MAIN = 2
        const val BAD_FRAME = 4
        const val SYNTHETIC_DEVICE_ID = 0x4254
    }
}
private class CaptureLog(
    private val manager: AudioManager,
    private val primary: List<ShortArray>,
    private val fixedRoute: InterruptionRoute? = null,
) {
    val captures = CopyOnWriteArrayList<SyntheticCapture>()
    private val next = AtomicInteger(0)
    fun create(): MonitorCapture {
        val frames = if (next.getAndIncrement() == 0) primary else emptyList()
        return SyntheticCapture(
            manager, frames, aecAvailable = true, aecActive = true, fixedRoute = fixedRoute,
        ).also { captures.add(it) }
    }
    fun allClosed(): Boolean = captures.isNotEmpty() && captures.all { it.isClosed() }
    fun assertHealthy(allowedRoutes: Set<InterruptionRoute>) {
        assertTrue("At least one capture should be created", captures.isNotEmpty())
        captures.forEachIndexed { index, capture ->
            assertEquals("Capture $index should open once", 1, capture.openCount.get())
            assertTrue("Capture $index should close", capture.closeCount.get() >= 1)
            assertFalse("Capture $index opened on main", capture.hasViolation(SyntheticCapture.OPEN_ON_MAIN))
            assertFalse("Capture $index read on main", capture.hasViolation(SyntheticCapture.READ_ON_MAIN))
            assertFalse("Capture $index wrong frame size", capture.hasViolation(SyntheticCapture.BAD_FRAME))
            assertEquals("Capture $index read after close", 0, capture.readsAfterClose.get())
            assertTrue("Capture $index route supported", capture.openRoute.get() in allowedRoutes)
        }
        assertTrue("Primary capture should read audio", captures.first().readCount.get() > 0)
    }
}
private class FakeRecognizer(
    private val captureLog: CaptureLog, private val answer: String?,
    private val expectedPrefix: ShortArray,
    private val statusProvider: () -> InterruptionStatus? = { null },
    private val gate: CompletableDeferred<Unit>? = null,
    private val failOnRecognize: Boolean = false,
) {
    val calls = AtomicInteger()
    val entered = CountDownLatch(1)
    val exited = CountDownLatch(1)
    val cancelled = AtomicBoolean()
    val closedBeforeProvider = AtomicBoolean()
    val retainsPreRoll = AtomicBoolean()
    val statusAtProvider = AtomicReference<InterruptionStatus?>()
    val languageSeen = AtomicReference<String?>()
    val reportedCount = AtomicInteger(-1)
    val audioSnapshot = AtomicReference<ShortArray?>()
    val providedPcm = AtomicReference<ShortArray?>()
    suspend fun recognize(context: Context, language: String, audio: ShortArray, count: Int): String? {
        try {
            calls.incrementAndGet()
            languageSeen.set(language)
            reportedCount.set(count)
            providedPcm.set(audio)
            statusAtProvider.set(statusProvider())
            closedBeforeProvider.set(captureLog.captures.lastOrNull()?.isClosed() == true)
            val snapshot = audio.copyOfRange(0, if (count in 1..audio.size) count else audio.size)
            audioSnapshot.set(snapshot)
            // Exact sample-0 prefix comparison; the fixture's first sample is zero (fade-in),
            // so no first-nonzero assumption is used.
            retainsPreRoll.set(snapshot.size >= expectedPrefix.size &&
                expectedPrefix.indices.all { snapshot[it] == expectedPrefix[it] })
            entered.countDown()
            try {
                gate?.await()
            } catch (e: CancellationException) {
                cancelled.set(true)
                throw e
            }
            if (failOnRecognize) throw IllegalStateException("Synthetic recognizer failure")
            return answer
        } finally {
            exited.countDown()
        }
    }
}
private class PlaybackHandle(
    val interruption: AndroidInterruption, val playback: ReplyPlayback, val sinkFd: FileDescriptor,
    val started: CountDownLatch, val finished: CountDownLatch,
    val completed: AtomicBoolean, val failed: AtomicReference<VoiceFailure?>,
)
private fun startSilentPlayback(
    inst: Instrumentation, context: Context, listener: InterruptionListener,
    captureLog: CaptureLog, recognizer: FakeRecognizer, beforePlayback: suspend () -> Unit,
): PlaybackHandle {
    lateinit var interruption: AndroidInterruption
    lateinit var playback: ReplyPlayback
    lateinit var fd: FileDescriptor
    val started = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val completed = AtomicBoolean(false)
    val failed = AtomicReference<VoiceFailure?>()
    inst.runOnMainSync {
        interruption = AndroidInterruption(
            context = context,
            listener = listener,
            createCapture = captureLog::create,
            recognize = { ctx, language, audio, count -> recognizer.recognize(ctx, language, audio, count) },
        )
        playback = ReplyPlayback(
            attributes = communicationAttributes(),
            onStarted = {
                interruption.start(playback, SYNTHETIC_REPLY_TEXT)
                started.countDown()
            },
            beforePlayback = beforePlayback,
        )
        val sink = requireNotNull(playback.openSink()) { "Playback sink unavailable" }
        fd = sink.fileDescriptor
        writeSilentWav(sink, PLAYBACK_SECONDS)
        playback.start(
            onCompleted = {
                completed.set(true); interruption.finish(playback); finished.countDown()
            },
            onFailed = { failure ->
                failed.set(failure); interruption.finish(playback); finished.countDown()
            },
        )
    }
    return PlaybackHandle(interruption, playback, fd, started, finished, completed, failed)
}
private class Case(
    val listener: RecordingListener, val captureLog: CaptureLog,
    val recognizer: FakeRecognizer, val handle: PlaybackHandle,
)
private fun buildNumericReport(
    result: RecordingListener.Recognized, statuses: List<InterruptionStatus>,
    pssBeforeKib: Long, pssDuringKib: Long, pssAfterKib: Long,
    capturePcmBytes: Long, playerReleaseUs: Long,
): Bundle = Bundle().apply {
    putInt("verified_count", 1)
    putLong("detection_ms", result.detectionMs)
    putLong("pause_ms", result.pauseMs)
    putLong("recognition_ms", result.recognitionMs)
    statuses.lastOrNull { it.cpuMs != null }?.cpuMs?.let { putLong("cpu_ms", it) }
    statuses.lastOrNull { it.monitoredMs != null }?.monitoredMs?.let { putLong("monitored_ms", it) }
    putLong("pss_before_kib", pssBeforeKib)
    putLong("pss_during_kib", pssDuringKib)
    putLong("pss_after_kib", pssAfterKib)
    putLong("capture_pcm_bytes", capturePcmBytes)
    putLong("player_release_us", playerReleaseUs)
}
private fun assertNumericReport(report: Bundle) {
    assertTrue("Required numeric keys missing", report.keySet().containsAll(REQUIRED_REPORT_KEYS))
    assertTrue("Unexpected report keys", (REQUIRED_REPORT_KEYS + OPTIONAL_REPORT_KEYS).containsAll(report.keySet()))
    assertTrue("Verified count should be numeric", report.getInt("verified_count") >= 1)
    REQUIRED_REPORT_KEYS.filter { it != "verified_count" }.forEach { key ->
        assertTrue("Report value $key must be non-negative", report.getLong(key) >= 0L)
    }
    OPTIONAL_REPORT_KEYS.forEach { key ->
        if (key in report.keySet()) assertTrue("Optional $key must be non-negative", report.getLong(key) >= 0L)
    }
}
@RunWith(AndroidJUnit4::class)
class AndroidInterruptionTest {
    @Before
    fun emulatorOnly() = assumeTrue("API 37 emulator only", Build.VERSION.SDK_INT == 37 && isEmulator())

    @Test
    fun verifiedInterruptionReportsMetricsReentrantStopAndCleanup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val gate = CompletableDeferred<Unit>()
        val listener = RecordingListener()
        var pssBefore = -1L
        var pssDuring = -1L
        var pssAfter = -1L
        var pcmBytes = -1L
        withCase(
            answer = SYNTHETIC_RECOGNITION,
            gate = gate,
            listener = listener,
            beforeStart = { pssBefore = Debug.getPss() },
            configure = { c ->
                c.listener.accept = {
                    c.handle.interruption.close(false)
                    c.handle.playback.release()
                    true
                }
            },
        ) { inst, _, _, c ->
            awaitProvider(inst, c, gated = true)
            pssDuring = Debug.getPss()
            pcmBytes = requireNotNull(c.recognizer.providedPcm.get()).size.toLong() * 2L
            val atProvider = requireNotNull(c.recognizer.statusAtProvider.get())
            assertEquals("Recognizer should run while verifying", InterruptionStage.VERIFYING, atProvider.stage)
            assertFalse("Recognizer must not run with an active AEC claim", atProvider.aecActive == true)
            assertTrue("Verifying status should be emitted", c.listener.statuses.any { it.stage == InterruptionStage.VERIFYING })
            gate.complete(Unit)
            assertTrue("Provider should return", c.recognizer.exited.await(2, TimeUnit.SECONDS))
            assertTrue("Verified result should arrive", waitUntil(inst, 4_000) {
                c.listener.results.isNotEmpty() && c.listener.lastActionNanos.get() >= 0L
            })
            assertEquals("Exactly one verified result", 1, c.listener.results.size)
            val result = c.listener.results.single()
            assertEquals(SYNTHETIC_RECOGNITION, result.text)
            assertLatencies(result)
            assertTrue("Successful verification must not report fallback/unavailable", c.listener.statuses.none {
                it.fallback != null || it.stage == InterruptionStage.UNAVAILABLE
            })
            assertFiniteMetrics(c.listener.statuses)
            assertTrue("Post-close route check must remain valid",
                c.captureLog.captures.first().checkRouteAfterClose.get() > 0)
            assertFalse("Reentrant stop closes sink", c.handle.sinkFd.valid())
            assertFalse("Reentrant close must not resume or complete", c.handle.completed.get())
            assertNull("Released playback must not fail", c.handle.failed.get())
            assertEquals("Reentrant close ends at IDLE", InterruptionStage.IDLE,
                c.listener.latestStatus.get()?.stage)
            var resumed = true
            inst.runOnMainSync { resumed = c.handle.playback.resumeAfterInterruption() }
            assertFalse("Released playback cannot resume", resumed)
            cleanup(inst, c.handle)
            assertClean(inst, c)
            assertEquals("Reentrant close must not create a new capture", 1, c.captureLog.captures.size)
            assertEquals("Capture PCM backing array size", INTERRUPTION_MAX_CAPTURE_SAMPLES * 2L, pcmBytes)
            assertEquals("No late verified result", 1, c.listener.results.size)
            pssAfter = Debug.getPss()
        }
        val releaseUs = listener.lastActionNanos.get() / 1_000L
        assertTrue("Player release interval must be finite", releaseUs in 0L..MAX_RELEASE_US)
        assertTrue("PSS samples should be positive", pssBefore > 0 && pssDuring > 0 && pssAfter > 0)
        val report = buildNumericReport(
            listener.results.single(), listener.statuses.toList(),
            pssBefore, pssDuring, pssAfter, pcmBytes, releaseUs,
        )
        assertNumericReport(report)
        inst.sendStatus(METRIC_STATUS_CODE, report)
    }

    @Test
    fun nullRecognitionReportsUnavailableAndResumesSamePlayerWithoutNewCapture() {
        withCase(answer = null) { inst, _, _, c ->
            awaitProvider(inst, c)
            assertTrue("Null result should report unavailable", waitUntil(inst, 5_000) {
                c.listener.statuses.any {
                    it.stage == InterruptionStage.UNAVAILABLE && it.fallback == InterruptionFallback.AUDIO_NOT_READ
                }
            })
            awaitPlaybackComplete(inst, c)
            assertTrue("Null result must not verify", c.listener.results.isEmpty())
            assertEquals("Null result must not reopen a capture", 1, c.captureLog.captures.size)
            assertClean(inst, c)
        }
    }

    @Test
    fun verifiedBlankRecognitionMayReopenOnceAndResumesSamePlayer() {
        withCase(answer = "") { inst, _, _, c ->
            awaitProvider(inst, c)
            awaitPlaybackComplete(inst, c)
            assertTrue("Blank result must not verify", c.listener.results.isEmpty())
            assertTrue("Blank result may reopen at most once", c.captureLog.captures.size in 1..2)
            assertClean(inst, c)
        }
    }

    @Test
    fun ignoredRecognizedInputResumesSamePlayerAndReportsOnce() {
        val listener = RecordingListener().apply { accept = { false } }
        withCase(answer = SYNTHETIC_RECOGNITION, listener = listener) { inst, _, _, c ->
            awaitProvider(inst, c)
            assertTrue("Ignored input should be reported", waitUntil(inst, 4_000) { listener.results.size == 1 })
            assertEquals(SYNTHETIC_RECOGNITION, listener.results.single().text)
            awaitPlaybackComplete(inst, c)
            assertEquals("Ignored result should be reported once", 1, listener.results.size)
            assertTrue("Ignored input may reopen at most once", c.captureLog.captures.size in 1..2)
            assertClean(inst, c)
        }
    }

    @Test
    fun recognizerExceptionResumesSamePlayerAndReportsUnavailable() {
        withCase(answer = null, failOnRecognize = true) { inst, _, _, c ->
            awaitProvider(inst, c)
            assertTrue("Recognizer exception should report unavailable", waitUntil(inst, 5_000) {
                c.listener.statuses.any {
                    it.stage == InterruptionStage.UNAVAILABLE && it.fallback == InterruptionFallback.RECOGNIZER
                }
            })
            awaitPlaybackComplete(inst, c)
            assertTrue("Recognizer failure must not submit", c.listener.results.isEmpty())
            assertEquals("Recognizer failure must not reopen capture", 1, c.captureLog.captures.size)
            assertClean(inst, c)
        }
    }

    @Test
    fun muteCloseWhileVerifyingResumesSamePlayerWithoutLateResult() {
        val gate = CompletableDeferred<Unit>()
        withCase(answer = SYNTHETIC_RECOGNITION, gate = gate) { inst, _, _, c ->
            awaitProvider(inst, c, gated = true)
            inst.runOnMainSync { c.handle.interruption.close(true) }
            gate.complete(Unit)
            assertTrue("Provider should finish/cancel", c.recognizer.exited.await(3, TimeUnit.SECONDS))
            inst.waitForIdleSync()
            awaitPlaybackComplete(inst, c)
            assertTrue("Late verified result must be dropped", c.listener.results.isEmpty())
            assertClean(inst, c)
            assertTrue("No late result after cleanup", c.listener.results.isEmpty())
        }
    }

    @Test
    fun stopCloseWhileVerifyingDropsLateResultAndClosesCaptures() {
        val gate = CompletableDeferred<Unit>()
        withCase(answer = SYNTHETIC_RECOGNITION, gate = gate) { inst, _, _, c ->
            awaitProvider(inst, c, gated = true)
            inst.runOnMainSync {
                c.handle.interruption.close(false)
                c.handle.playback.release()
            }
            gate.complete(Unit)
            assertTrue("Provider should finish/cancel", c.recognizer.exited.await(3, TimeUnit.SECONDS))
            inst.waitForIdleSync()
            assertFalse("Stopped playback closes sink", c.handle.sinkFd.valid())
            assertFalse("Stopped playback must not complete", c.handle.completed.get())
            assertTrue("Stop close must drop late verified result", c.listener.results.isEmpty())
            assertClean(inst, c)
            assertTrue("No late result after cleanup", c.listener.results.isEmpty())
        }
    }

    /**
     * Uses a real speaker-to-earpiece route switch when an earpiece exists; on a speaker-only
     * emulator, the synthetic capture injects a post-close ROUTE failure instead. Both paths
     * must cancel the gated recognition before the test releases it, drop the delayed result,
     * and resume the same player.
     */
    @Test
    fun postCloseRouteChangeOrInjectedRouteFailureCancelsRecognitionAndResumesSafely() {
        val gate = CompletableDeferred<Unit>()
        withCase(answer = SYNTHETIC_RECOGNITION, gate = gate) { inst, manager, callAudio, c ->
            val earpiece = manager.getAvailableCommunicationDevices()
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            val mode = if (earpiece == null) "Simulated post-close route failure" else "Real post-close route change"
            awaitProvider(inst, c, gated = true)
            if (earpiece != null) {
                val earpieceId = earpiece.id
                var selected = false
                inst.runOnMainSync { selected = callAudio.select(earpieceId) }
                assertTrue("$mode: earpiece should select", selected)
                assertTrue("$mode: earpiece route should activate", waitUntil(inst, 3_000) {
                    manager.communicationDevice?.id == earpieceId
                })
            } else {
                c.captureLog.captures.first().injectedRouteChanged.set(true)
            }
            assertTrue("$mode must cancel suspended recognition", waitUntil(inst, 3_000) {
                c.recognizer.cancelled.get()
            })
            assertTrue("$mode must cancel before manual gate release",
                c.recognizer.exited.await(2, TimeUnit.SECONDS))
            gate.complete(Unit)
            inst.waitForIdleSync()
            awaitPlaybackComplete(inst, c)
            assertTrue("$mode must not submit delayed result", c.listener.results.isEmpty())
            assertTrue("$mode must not queue a follow-up",
                c.listener.statuses.none { it.stage == InterruptionStage.QUEUED })
            assertTrue("$mode must be observed by post-close checkRoute",
                c.captureLog.captures.first().checkRouteAfterClose.get() > 0)
            assertTrue("$mode may restart monitor once", c.captureLog.captures.size in 1..2)
            if (c.captureLog.captures.size > 1) {
                val expectedRoute = if (earpiece == null) InterruptionRoute.SPEAKER else InterruptionRoute.EARPIECE
                assertEquals("$mode restarted capture route", expectedRoute,
                    c.captureLog.captures[1].openRoute.get())
            }
            assertClean(inst, c, setOf(InterruptionRoute.SPEAKER, InterruptionRoute.EARPIECE))
        }
    }
    @Test
    fun bluetoothScoInterruptionAcceptsPositiveRecognizerResult() {
        withCase(
            answer = SYNTHETIC_RECOGNITION,
            captureRoute = InterruptionRoute.BLUETOOTH_SCO,
        ) { inst, _, _, c ->
            awaitProvider(inst, c, expectedRoute = InterruptionRoute.BLUETOOTH_SCO)
            assertTrue("Verified BT result should arrive", waitUntil(inst, 4_000) {
                c.listener.results.isNotEmpty()
            })
            assertEquals("Exactly one verified BT result", 1, c.listener.results.size)
            val result = c.listener.results.single()
            assertEquals(SYNTHETIC_RECOGNITION, result.text)
            assertLatencies(result)
            assertTrue("Successful BT verification must not report fallback/unavailable",
                c.listener.statuses.none {
                    it.fallback != null || it.stage == InterruptionStage.UNAVAILABLE
                })
            val monitoring = c.listener.statuses.firstOrNull { it.stage == InterruptionStage.MONITORING }
            assertEquals("BT monitoring route", InterruptionRoute.BLUETOOTH_SCO, monitoring?.route)
            assertTrue("Post-close BT route check should run",
                c.captureLog.captures.first().checkRouteAfterClose.get() > 0)
            assertFalse("Accepted BT interruption must not complete playback",
                c.handle.completed.get())
            cleanup(inst, c.handle)
            assertClean(inst, c, setOf(InterruptionRoute.BLUETOOTH_SCO))
            assertEquals("BT interruption must not create another capture",
                1, c.captureLog.captures.size)
            assertEquals("No late BT verified result", 1, c.listener.results.size)
        }
    }

    @Test
    fun changedBluetoothRouteDiscardsCandidateAndDoesNotRecaptureBuiltIn() {
        val gate = CompletableDeferred<Unit>()
        withCase(
            answer = SYNTHETIC_RECOGNITION,
            gate = gate,
            captureRoute = InterruptionRoute.BLUETOOTH_LE,
        ) { inst, _, _, c ->
            awaitProvider(inst, c, gated = true, expectedRoute = InterruptionRoute.BLUETOOTH_LE)
            c.captureLog.captures.first().injectedRouteChanged.set(true)
            assertTrue("Changed BT route must cancel recognition", waitUntil(inst, 3_000) {
                c.recognizer.cancelled.get()
            })
            assertTrue("Changed BT route must exit provider before gate release",
                c.recognizer.exited.await(2, TimeUnit.SECONDS))
            gate.complete(Unit)
            inst.waitForIdleSync()
            awaitPlaybackComplete(inst, c)
            assertTrue("Changed BT route must not accept result", c.listener.results.isEmpty())
            assertTrue("Changed BT route must fall back unavailable ROUTE",
                c.listener.statuses.any {
                    it.stage == InterruptionStage.UNAVAILABLE &&
                        it.fallback == InterruptionFallback.ROUTE
                })
            assertEquals("BT route failure must not recapture",
                1, c.captureLog.captures.size)
            assertEquals("Only the synthetic BT capture should exist",
                InterruptionRoute.BLUETOOTH_LE, c.captureLog.captures.first().openRoute.get())
            assertClean(inst, c, setOf(InterruptionRoute.BLUETOOTH_LE))
        }
    }

    @Test
    fun bluetoothStopCloseWhileVerifyingCancelsWithoutResumeOrLateResult() {
        val gate = CompletableDeferred<Unit>()
        withCase(
            answer = SYNTHETIC_RECOGNITION,
            gate = gate,
            captureRoute = InterruptionRoute.BLUETOOTH_SCO,
        ) { inst, _, _, c ->
            awaitProvider(inst, c, gated = true, expectedRoute = InterruptionRoute.BLUETOOTH_SCO)
            val pausedAt = requireNotNull(positionMs(inst, c.handle.playback))
            inst.runOnMainSync { c.handle.interruption.close(false) }
            gate.complete(Unit)
            assertTrue("Provider should finish/cancel",
                c.recognizer.exited.await(3, TimeUnit.SECONDS))
            inst.waitForIdleSync()
            Thread.sleep(200)
            inst.waitForIdleSync()
            assertTrue("Late BT result must be dropped", c.listener.results.isEmpty())
            assertNull("Close must not fail playback", c.handle.failed.get())
            assertFalse("Close must not complete paused playback", c.handle.completed.get())
            val stillPaused = requireNotNull(positionMs(inst, c.handle.playback))
            assertTrue(
                "Close without resume must keep playback paused from $pausedAt to $stillPaused",
                kotlin.math.abs(stillPaused - pausedAt) <= 100,
            )
            assertTrue("BT capture should close",
                c.captureLog.captures.first().isClosed())
            assertEquals("Close must not create another capture",
                1, c.captureLog.captures.size)
            assertEquals("Close ends at IDLE",
                InterruptionStage.IDLE, c.listener.latestStatus.get()?.stage)
            cleanup(inst, c.handle)
            assertClean(inst, c, setOf(InterruptionRoute.BLUETOOTH_SCO))
        }
    }

    @Test
    fun latchedBluetoothFallbackSurvivesFinishAndRestartOnSameInterruption() {
        withCase(
            answer = null,
            captureRoute = InterruptionRoute.BLUETOOTH_SCO,
        ) { inst, _, _, c ->
            awaitProvider(inst, c, expectedRoute = InterruptionRoute.BLUETOOTH_SCO)
            assertTrue("Null BT result should latch AUDIO_NOT_READ", waitUntil(inst, 5_000) {
                c.listener.statuses.any {
                    it.stage == InterruptionStage.UNAVAILABLE &&
                        it.fallback == InterruptionFallback.AUDIO_NOT_READ
                }
            })
            awaitPlaybackComplete(inst, c)
            val before = c.listener.statuses.size
            inst.runOnMainSync {
                c.handle.interruption.finish(c.handle.playback)
                c.handle.interruption.start(c.handle.playback, SYNTHETIC_REPLY_TEXT)
            }
            inst.waitForIdleSync()
            assertTrue("Restart on same interruption should report latch",
                c.listener.statuses.size > before)
            val latest = c.listener.latestStatus.get()
            assertEquals("Latched stage", InterruptionStage.UNAVAILABLE, latest?.stage)
            assertEquals("Latched fallback", InterruptionFallback.AUDIO_NOT_READ,
                latest?.fallback)
            assertEquals("Latched restart must not create capture",
                1, c.captureLog.captures.size)
            assertClean(inst, c, setOf(InterruptionRoute.BLUETOOTH_SCO))
        }
    }

    private fun withCase(
        answer: String?,
        gate: CompletableDeferred<Unit>? = null,
        listener: RecordingListener = RecordingListener(),
        failOnRecognize: Boolean = false,
        beforeStart: () -> Unit = {},
        configure: (Case) -> Unit = {},
        captureRoute: InterruptionRoute? = null,
        block: (Instrumentation, AudioManager, AndroidCallAudio, Case) -> Unit,
    ) {
        val inst = InstrumentationRegistry.getInstrumentation()
        withCallAudio { context, manager, callAudio ->
            beforeStart()
            var case: Case? = null
            try {
                val captureLog = CaptureLog(manager, primarySpeechStream(), fixedRoute = captureRoute)
                val recognizer = FakeRecognizer(
                    captureLog, answer, PRE_ROLL_PREFIX,
                    { listener.latestStatus.get() }, gate, failOnRecognize,
                )
                val handle = startSilentPlayback(
                    inst, context, listener, captureLog, recognizer,
                    beforePlayback = { callAudio.beforePlayback() },
                )
                val c = Case(listener, captureLog, recognizer, handle)
                case = c
                configure(c)
                block(inst, manager, callAudio, c)
            } finally {
                gate?.complete(Unit)
                cleanup(inst, case?.handle)
            }
        }
    }
    private fun awaitProvider(
        inst: Instrumentation,
        case: Case,
        gated: Boolean = false,
        expectedRoute: InterruptionRoute = InterruptionRoute.SPEAKER,
    ) {
        assertTrue("Playback should start", case.handle.started.await(5, TimeUnit.SECONDS))
        inst.waitForIdleSync()
        assertTrue("Recognition should be requested", case.recognizer.entered.await(6, TimeUnit.SECONDS))
        if (!gated) assertTrue("Provider should return", case.recognizer.exited.await(2, TimeUnit.SECONDS))
        assertRecognizerCalled(case, expectedRoute)
    }
    private fun assertRecognizerCalled(case: Case, expectedRoute: InterruptionRoute) {
        assertTrue("Recorder must close before provider", case.recognizer.closedBeforeProvider.get())
        assertTrue("Recognized audio must retain pre-roll", case.recognizer.retainsPreRoll.get())
        assertEquals("Recognition language", LANGUAGE, case.recognizer.languageSeen.get())
        assertTrue("Recognition audio should be non-empty", case.recognizer.audioSnapshot.get()?.isNotEmpty() == true)
        assertTrue("Sample count should be positive", case.recognizer.reportedCount.get() > 0)
        assertEquals("One recognition request", 1, case.recognizer.calls.get())
        val monitoring = case.listener.statuses.firstOrNull { it.stage == InterruptionStage.MONITORING }
        assertNotNull("Monitoring status should be emitted", monitoring)
        assertEquals("Monitoring route", expectedRoute, monitoring?.route)
        assertNull("Monitoring must not fall back", monitoring?.fallback)
    }
    private fun positionMs(inst: Instrumentation, playback: ReplyPlayback): Int? {
        val value = AtomicReference<Int?>()
        inst.runOnMainSync { value.set(playback.positionMs()) }
        return value.get()
    }
    private fun assertLatencies(result: RecordingListener.Recognized) {
        listOf(
            "detection" to result.detectionMs,
            "pause" to result.pauseMs,
            "recognition" to result.recognitionMs,
        ).forEach { (name, value) ->
            assertTrue("$name latency must be finite/non-negative", value in 0L..MAX_METRIC_MS)
        }
    }
    private fun awaitPlaybackComplete(inst: Instrumentation, case: Case) {
        assertTrue("Same player should finish", case.handle.finished.await(10, TimeUnit.SECONDS))
        inst.waitForIdleSync()
        assertNull("Playback must not fail", case.handle.failed.get())
        assertTrue("Same playback should complete", case.handle.completed.get())
        assertFalse("Completed playback should close its sink", case.handle.sinkFd.valid())
    }
    private fun assertPcmWiped(inst: Instrumentation, recognizer: FakeRecognizer) {
        val pcm = recognizer.providedPcm.get()
        assertNotNull("Provider should receive captured PCM", pcm)
        assertTrue("Original captured PCM must be wiped after use",
            waitUntil(inst, 2_000) { pcm!!.all { it.toInt() == 0 } })
    }
    private fun assertFiniteMetrics(statuses: List<InterruptionStatus>) {
        statuses.forEach { status ->
            status.cpuMs?.let { assertTrue("CPU time must be finite/non-negative", it in 0L..MAX_METRIC_MS) }
            status.monitoredMs?.let {
                assertTrue("Monitored time must be finite/non-negative", it in 0L..MAX_METRIC_MS)
            }
        }
    }
    private fun assertClean(inst: Instrumentation, case: Case, allowedRoutes: Set<InterruptionRoute> = setOf(InterruptionRoute.SPEAKER)) {
        assertFiniteMetrics(case.listener.statuses)
        awaitClean(inst, case.captureLog, allowedRoutes)
        assertPcmWiped(inst, case.recognizer)
    }
    private fun withCallAudio(block: (Context, AudioManager, AndroidCallAudio) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val speakerId = requireNotNull(manager.getAvailableCommunicationDevices().firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }) { "No built-in speaker route" }.id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var callAudio: AndroidCallAudio? = null
        try {
            scenario.onActivity { }
            val lost = AtomicBoolean(false)
            lateinit var call: AndroidCallAudio
            var selected = false
            inst.runOnMainSync {
                call = AndroidCallAudio(context)
                call.acquire { lost.set(true) }
                selected = call.select(speakerId)
            }
            callAudio = call
            inst.waitForIdleSync()
            assertTrue("Speaker should select", selected)
            assertTrue("Speaker route should activate", waitUntil(inst, 3_000) {
                manager.communicationDevice?.id == speakerId
            })
            block(context, manager, call)
            assertFalse("Call audio focus should stay held", lost.get())
        } finally {
            inst.runOnMainSync { runCatching { callAudio?.release() } }
            inst.waitForIdleSync()
            scenario.close()
        }
    }
    private fun awaitClean(inst: Instrumentation, captureLog: CaptureLog, allowedRoutes: Set<InterruptionRoute>) {
        assertTrue("All captures should close", waitUntil(inst, 3_000) { captureLog.allClosed() })
        Thread.sleep(60); inst.waitForIdleSync()
        val count = captureLog.captures.size
        val reads = captureLog.captures.map { it.readCount.get() }
        Thread.sleep(120); inst.waitForIdleSync()
        assertEquals("No capture should open after close", count, captureLog.captures.size)
        assertEquals("No reads should continue after close", reads, captureLog.captures.map { it.readCount.get() })
        captureLog.assertHealthy(allowedRoutes)
    }
    private fun cleanup(inst: Instrumentation, handle: PlaybackHandle?) {
        inst.runOnMainSync {
            runCatching { handle?.interruption?.close(false) }
            runCatching { handle?.playback?.release() }
        }
        inst.waitForIdleSync()
    }
}
