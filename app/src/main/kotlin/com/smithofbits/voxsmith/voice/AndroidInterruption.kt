package com.smithofbits.voxsmith.voice

import android.content.Context
import android.os.Debug
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionFallback.*
import com.smithofbits.voxsmith.core.InterruptionListener
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionRoute.SPEAKER
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStage.*
import com.smithofbits.voxsmith.core.InterruptionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

private const val ROUTE_CHECK_FRAMES = 5 // 100 ms at 20 ms frames
private const val ROUTE_WATCH_MS = 100L
private const val REFERENCE_REALIGN_FRAMES = 20 // 400 ms
private const val TAIL_FRAMES = 7 // ~140 ms before post-tail voice counts
private const val ECHO_TAIL_FRAMES = 20 // ~400 ms post-pause correlated-echo window
private const val ABSENT_LIMIT_FRAMES = 21 // ~420 ms post-pause no-voice rejection
private const val CPU_UNSET = Long.MIN_VALUE
private const val CPU_UNSUPPORTED = -1L

private fun InterruptionRoute?.isBluetoothRoute(): Boolean =
    this == InterruptionRoute.BLUETOOTH_SCO || this == InterruptionRoute.BLUETOOTH_LE

private fun InterruptionRoute?.allowsRouteRecapture(): Boolean =
    this == InterruptionRoute.EARPIECE || this == InterruptionRoute.SPEAKER

/**
 * Main-confined interruption orchestrator for one enabled, unmuted turn.
 *
 * One worker reads 20 ms frames serially on IO while a chunk plays. A gate candidate pauses the
 * same player on Main; rejection, capture/route failure, or mute resumes it, while Stop/end
 * (`close(false)`) never resumes. Capture closes before buffered recognition; route checks
 * bracket and watch recognition. During the first ~400 ms after a pause, frames that correlate
 * with the paused playback reference are replaced with silence and never counted as voice.
 * ShortSpeechEvidence may carry a brief command that ended before post-tail verification; its
 * recognition must reach the normal 900 ms endpoint and then contain at most three words with
 * no token shared with the playing chunk. Null buffered input latches AUDIO_NOT_READ; bounded
 * blank or rejected-callback retries latch as RECOGNIZER. Frame, mic buffer, gate, short
 * evidence, reference, and capture are cleaned in `finally`, including on cancellation.
 *
 * `detectionMs` = onsetFrames * 20; `pauseMs` = detection-to-pause; `recognitionMs` =
 * detection-to-result. `cpuMs` is worker-thread CPU for synchronous capture/gate work (null if
 * unsupported); `monitoredMs` is monitoring wall time.
 */
internal class AndroidInterruption(
    context: Context,
    private val listener: InterruptionListener,
    private val createCapture: () -> MonitorCapture = { CommunicationCapture(context) },
    private val recognize: suspend (Context, String, ShortArray, Int) -> String? = ::recognizeBuffered,
) {
    private val appContext = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var current: Session? = null
    private var falseAttempts = 0
    private var latched: InterruptionFallback? = null
    private var lastStage: InterruptionStage? = null

    fun start(playback: ReplyPlayback, text: String) {
        val existing = current
        if (existing?.playback === playback) return
        if (existing != null) {
            terminate(existing, IDLE, null, resume = false, cancelJob = true)
        }
        val blocked = latched
        if (blocked != null) {
            emitStatus(InterruptionStatus(stage = UNAVAILABLE, fallback = blocked))
            return
        }
        val session = Session(playback, text)
        current = session
        emitStatus(statusFor(session, STARTING, null))
        if (isCurrent(session)) {
            worker = scope.launch { runSession(session) }
        }
    }

    fun finish(playback: ReplyPlayback) {
        val session = current ?: return
        if (session.playback === playback) {
            terminate(session, IDLE, null, resume = false, cancelJob = true)
        }
    }

    fun close(resume: Boolean) {
        val target = if (resume) MUTED else IDLE
        val session = current
        if (session != null) {
            terminate(session, target, null, resume = resume, cancelJob = true)
        } else if (lastStage != target) {
            emitStatus(InterruptionStatus(stage = target))
        }
    }

    private fun isCurrent(session: Session): Boolean = current === session

    private fun emitStatus(status: InterruptionStatus) {
        lastStage = status.stage
        try {
            listener.onStatus(status)
        } catch (_: Exception) {
            // Status observers must not break monitoring or playback recovery.
        }
    }

    private fun statusFor(
        session: Session,
        stage: InterruptionStage,
        fallback: InterruptionFallback?,
        freeze: Boolean = false,
    ): InterruptionStatus {
        val start = session.monitoredStart
        val end = session.monitoredEnd ?: if (freeze && start > 0L) {
            System.nanoTime().also { session.monitoredEnd = it }
        } else {
            null
        }
        val monitored = if (start > 0L) {
            ((end ?: System.nanoTime()) - start).coerceAtLeast(0L) / 1_000_000L
        } else {
            null
        }
        return InterruptionStatus(
            stage = stage,
            route = session.route,
            aecAvailable = session.aecAvailable,
            aecActive = session.aecActive,
            fallback = fallback,
            cpuMs = session.cpu.snapshotMs(),
            monitoredMs = monitored,
        )
    }

    private fun closeCapture(session: Session) {
        val capture = session.capture
        session.capture = null
        if (capture != null) {
            closeQuietly(capture)
            session.aecActive = false
        }
    }

    private fun closeQuietly(capture: MonitorCapture?) {
        if (capture == null) return
        try {
            capture.close()
        } catch (_: Exception) {
        }
    }

    private fun livePosition(session: Session): Int? =
        try {
            session.playback.positionMs()
        } catch (_: Exception) {
            null
        }

    private fun tryResume(playback: ReplyPlayback): Boolean =
        try {
            playback.resumeAfterInterruption()
        } catch (_: Exception) {
            false
        }

    private fun resumePaused(session: Session): Boolean {
        if (!session.paused) return true
        session.paused = false
        val resumed = tryResume(session.playback)
        if (!isCurrent(session)) return false
        if (!resumed) {
            terminate(session, UNAVAILABLE, null, resume = false, cancelJob = false)
            return false
        }
        return true
    }

    private fun failTerm(session: Session, fallback: InterruptionFallback, latch: Boolean = false): Boolean =
        terminate(session, UNAVAILABLE, fallback, resume = false, latch = latch, cancelJob = false)

    private fun failOnMain(session: Session, fallback: InterruptionFallback, latch: Boolean = false) {
        if (resumePaused(session)) {
            failTerm(session, fallback, latch)
        }
    }

    /** Single termination path: detaches, closes capture, optionally resumes, reports once. */
    private fun terminate(
        session: Session,
        stage: InterruptionStage,
        fallback: InterruptionFallback?,
        resume: Boolean,
        latch: Boolean = false,
        cancelJob: Boolean = true,
    ): Boolean {
        if (!isCurrent(session)) return false
        current = null
        if (cancelJob) worker?.cancel()
        worker = null
        closeCapture(session)
        val wasPaused = session.paused
        session.paused = false
        val resumed = if (resume && wasPaused) tryResume(session.playback) else true
        if (latch && fallback != null) latched = fallback
        val failedResume = resume && wasPaused && !resumed
        val outputStage = if (failedResume && stage != MUTED) UNAVAILABLE else stage
        session.stage = outputStage
        emitStatus(statusFor(session, outputStage, if (failedResume) null else fallback, freeze = true))
        return true
    }

    private fun resumeOrTerminate(session: Session, fallback: InterruptionFallback?) {
        if (!isCurrent(session)) return
        if (session.paused) {
            session.paused = false
            tryResume(session.playback)
        }
        if (!isCurrent(session)) return
        if (fallback == null) {
            terminate(session, IDLE, null, resume = false, cancelJob = false)
        } else {
            failTerm(session, fallback)
        }
    }

    /** Returns true when a route change permits one capture restart. Main thread only. */
    private fun handleRouteOrFailure(session: Session, fallback: InterruptionFallback): Boolean {
        if (!isCurrent(session)) return false
        closeCapture(session)
        if (!resumePaused(session)) return false
        if (fallback == ROUTE && session.route.allowsRouteRecapture() &&
            session.routeRestarts < 1
        ) {
            session.routeRestarts++
            return true
        }
        terminate(session, UNAVAILABLE, fallback, resume = false, cancelJob = false)
        return false
    }

    private fun rejectCandidate(
        session: Session,
        latchFallback: InterruptionFallback?,
        captureClosed: Boolean,
    ): Next {
        if (!isCurrent(session) || !resumePaused(session)) return Next.STOP
        falseAttempts++
        if (falseAttempts >= 2) {
            terminate(
                session,
                UNAVAILABLE,
                latchFallback ?: RECOGNIZER,
                resume = false,
                latch = true,
                cancelJob = false,
            )
            return Next.STOP
        }
        val now = System.nanoTime()
        val position = livePosition(session)
        if (position == null) {
            failTerm(session, REFERENCE)
            return Next.STOP
        }
        if (captureClosed) {
            session.monitoredStart = 0L
            session.monitoredEnd = null
            session.cpu = CpuMeter()
            return Next.RECAPTURE
        }
        session.cpu = CpuMeter()
        session.anchor = TimedPosition(position, now)
        session.monitoredStart = now
        session.monitoredEnd = null
        session.stage = MONITORING
        emitStatus(statusFor(session, MONITORING, null))
        return if (isCurrent(session)) Next.MONITOR else Next.STOP
    }

    private fun pauseOnMain(session: Session): Long? {
        if (!isCurrent(session) || session.stage != MONITORING) return null
        val paused = try {
            session.playback.pauseForInterruption()
        } catch (_: Exception) {
            tryResume(session.playback)
            false
        }
        if (!paused) {
            terminate(session, IDLE, null, resume = false, cancelJob = false)
            return null
        }
        val pauseNanos = System.nanoTime()
        session.paused = true
        session.stage = VERIFYING
        emitStatus(statusFor(session, VERIFYING, null))
        return if (isCurrent(session)) pauseNanos else null
    }

    private fun prepareCaptureOnMain(session: Session, announce: Boolean): MonitorCapture? {
        if (!isCurrent(session)) return null
        if (livePosition(session) == null) {
            failTerm(session, REFERENCE)
            return null
        }
        val capture = try {
            createCapture()
        } catch (_: Exception) {
            failTerm(session, CAPTURE)
            return null
        }
        session.capture = capture
        session.stage = STARTING
        session.monitoredStart = 0L
        session.monitoredEnd = null
        session.cpu = CpuMeter()
        if (announce) {
            emitStatus(statusFor(session, STARTING, null))
            if (!isCurrent(session)) return null
        }
        return capture
    }

    private fun openOnMain(session: Session, capture: MonitorCapture, open: InterruptionStatus): Boolean {
        if (!isCurrent(session) || session.capture !== capture) {
            closeQuietly(capture)
            return false
        }
        session.route = open.route
        session.aecAvailable = open.aecAvailable
        session.aecActive = open.aecActive
        if (open.stage != MONITORING) {
            terminate(
                session,
                UNAVAILABLE,
                open.fallback,
                resume = false,
                latch = open.fallback == UNSUPPORTED,
                cancelJob = false,
            )
            return false
        }
        val now = System.nanoTime()
        val position = livePosition(session)
        if (position == null) {
            failTerm(session, REFERENCE)
            return false
        }
        session.monitoredStart = now
        session.monitoredEnd = null
        session.cpu = CpuMeter()
        session.anchor = TimedPosition(position, now)
        session.stage = MONITORING
        emitStatus(statusFor(session, MONITORING, null))
        return isCurrent(session)
    }

    private suspend fun runSession(session: Session) {
        val frame = ShortArray(INTERRUPTION_FRAME_SAMPLES)
        var reference: ShortArray? = null
        var capture: MonitorCapture? = null
        try {
            if (!isCurrent(session)) return
            val source = try {
                session.playback.referenceSource()
            } catch (_: Exception) {
                null
            }
            if (source == null) {
                failTerm(session, REFERENCE)
                return
            }
            source.use { fd ->
                withContext(Dispatchers.IO) {
                    val pcm = try {
                        readPlaybackReference(fd)
                    } catch (_: Exception) {
                        null
                    }
                    if (pcm != null && pcm.isNotEmpty()) {
                        reference = pcm
                    }
                }
            }
            if (!isCurrent(session)) return
            val ref = reference ?: run {
                failTerm(session, REFERENCE)
                return
            }
            var announce = false
            while (currentCoroutineContext().isActive && isCurrent(session)) {
                val nextCapture = prepareCaptureOnMain(session, announce) ?: return
                capture = nextCapture
                val open = withContext(Dispatchers.IO) {
                    try {
                        nextCapture.open()
                    } catch (_: Exception) {
                        InterruptionStatus(stage = UNAVAILABLE, fallback = CAPTURE)
                    }
                }
                val opened = withContext(Dispatchers.Main.immediate) {
                    openOnMain(session, nextCapture, open)
                }
                if (!opened) return
                val route = session.route
                val outcome = withContext(Dispatchers.IO) {
                    runCaptureLoop(session, ref, nextCapture, frame, route)
                }
                closeQuietly(capture)
                capture = null
                frame.fill(0)
                if (outcome != Next.RECAPTURE || !isCurrent(session)) return
                announce = true
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                resumeOrTerminate(session, null)
            }
            throw e
        } catch (_: Exception) {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                resumeOrTerminate(session, CAPTURE)
            }
        } finally {
            frame.fill(0)
            session.buffer.wipe()
            session.gate.clear()
            session.shortSpeech.clear()
            reference?.fill(0)
            closeQuietly(capture)
        }
    }

    private fun checkRouteOnly(capture: MonitorCapture): InterruptionFallback? =
        try {
            capture.checkRoute()
        } catch (_: Exception) {
            CAPTURE
        }

    private fun readChecked(
        capture: MonitorCapture,
        frame: ShortArray,
        checkRoute: Boolean,
    ): InterruptionFallback? {
        val read = try {
            capture.read(frame)
        } catch (_: Exception) {
            CAPTURE
        }
        if (read != null) return read
        return if (checkRoute) checkRouteOnly(capture) else null
    }

    private suspend fun failureNext(session: Session, fallback: InterruptionFallback): Next {
        val restart = withContext(Dispatchers.Main.immediate) {
            handleRouteOrFailure(session, fallback)
        }
        return if (restart) Next.RECAPTURE else Next.STOP
    }

    /**
     * Reference head near the real pause: detection anchor plus elapsed to pause, bounded by the
     * 400 ms tail window. Held fixed for the tail echo check so it does not advance indefinitely.
     */
    private fun tailReferenceCenter(
        anchor: TimedPosition,
        referenceSize: Int,
        detectionNanos: Long,
        pauseNanos: Long,
    ): Int {
        val atDetection = referenceEndSample(anchor, detectionNanos, referenceSize)
        val advanceMs = minOf(
            elapsedMs(detectionNanos, pauseNanos),
            ECHO_TAIL_FRAMES * INTERRUPTION_FRAME_MS,
        )
        val advanceSamples = advanceMs * INTERRUPTION_SAMPLE_RATE / 1_000L
        return (atDetection + advanceSamples).coerceIn(0L, referenceSize.toLong()).toInt()
    }

    private suspend fun runCaptureLoop(
        session: Session,
        reference: ShortArray,
        capture: MonitorCapture,
        frame: ShortArray,
        route: InterruptionRoute?,
    ): Next {
        var anchor = session.anchor
        var meter = session.cpu
        var sinceRealign = 0
        var routeCounter = 0
        try {
            // Clearing resets gate filters/evidence; the gate gathers its own onset evidence,
            // so no extra delay discards one-shot or short commands.
            session.gate.clear()
            session.buffer.wipe()
            session.shortSpeech.clear()
            while (currentCoroutineContext().isActive) {
                frame.fill(0)
                val cpuStart = Debug.threadCpuTimeNanos()
                routeCounter++
                val check = routeCounter >= ROUTE_CHECK_FRAMES
                if (check) routeCounter = 0
                var failure = readChecked(capture, frame, check)
                var candidate = false
                var echo = false
                var onset = 0
                var briefEvidence = false
                if (failure == null) {
                    try {
                        val referenceEnd = referenceEndSample(anchor, System.nanoTime(), reference.size)
                        candidate = session.gate.process(frame, reference, referenceEnd)
                        echo = session.gate.echo
                        onset = session.gate.onsetFrames
                        session.buffer.addPreRoll(frame, echoOnly = echo)
                        session.shortSpeech.record(frame, reference, referenceEnd, echo)
                        if (candidate) {
                            briefEvidence = session.shortSpeech.allowsBriefSpeech()
                        }
                    } catch (_: Exception) {
                        failure = CAPTURE
                    }
                }
                meter.record(cpuStart, Debug.threadCpuTimeNanos())
                currentCoroutineContext().ensureActive()
                if (failure != null) return failureNext(session, failure)
                sinceRealign++
                if (candidate) {
                    val detectionNanos = System.nanoTime()
                    val detectionMs = onset.coerceAtLeast(0).toLong() * INTERRUPTION_FRAME_MS
                    if (route.isBluetoothRoute()) {
                        val prePauseFailure = checkRouteOnly(capture)
                        if (prePauseFailure != null) {
                            return failureNext(session, prePauseFailure)
                        }
                    }
                    val pauseNanos = withContext(Dispatchers.Main.immediate) {
                        pauseOnMain(session)
                    } ?: return Next.STOP
                    val pauseMs = elapsedMs(detectionNanos, pauseNanos)
                    val tailReferenceEnd = tailReferenceCenter(
                        anchor,
                        reference.size,
                        detectionNanos,
                        pauseNanos,
                    )
                    val next = verifyAndRecognize(
                        session = session,
                        reference = reference,
                        capture = capture,
                        frame = frame,
                        route = route,
                        meter = meter,
                        detectionNanos = detectionNanos,
                        detectionMs = detectionMs,
                        pauseMs = pauseMs,
                        tailReferenceEnd = tailReferenceEnd,
                        briefEvidence = briefEvidence,
                    )
                    if (next != Next.MONITOR) return next
                    anchor = session.anchor
                    meter = session.cpu
                    sinceRealign = 0
                    routeCounter = 0
                    session.gate.clear()
                    session.buffer.wipe()
                    session.shortSpeech.clear()
                    continue
                }
                if (sinceRealign >= REFERENCE_REALIGN_FRAMES) {
                    sinceRealign = 0
                    val polled = withContext(Dispatchers.Main.immediate) {
                        if (!isCurrent(session)) {
                            null
                        } else {
                            val now = System.nanoTime()
                            livePosition(session)?.let { TimedPosition(it, now) }
                        }
                    }
                    if (polled != null) anchor = polled
                    currentCoroutineContext().ensureActive()
                }
            }
            return Next.STOP
        } finally {
            frame.fill(0)
            session.buffer.wipe()
            session.gate.clear()
            session.shortSpeech.clear()
        }
    }

    private suspend fun verifyAndRecognize(
        session: Session,
        reference: ShortArray,
        capture: MonitorCapture,
        frame: ShortArray,
        route: InterruptionRoute?,
        meter: CpuMeter,
        detectionNanos: Long,
        detectionMs: Long,
        pauseMs: Long,
        tailReferenceEnd: Int,
        briefEvidence: Boolean,
    ): Next {
        try {
            if (!session.buffer.beginCapture()) {
                return failureNext(session, CAPTURE)
            }
            val requiredPostTail = if (route == SPEAKER) 2 else 1
            var postFrames = 0
            var postTailVoiced = 0
            var verifiedByVoice = false
            var briefOnly = false
            var routeCounter = 0
            while (currentCoroutineContext().isActive) {
                frame.fill(0)
                val cpuStart = Debug.threadCpuTimeNanos()
                routeCounter++
                val check = routeCounter >= ROUTE_CHECK_FRAMES
                if (check) routeCounter = 0
                var failure = readChecked(capture, frame, check)
                var voice = false
                var continuation = ContinuationResult.CONTINUE
                if (failure == null) {
                    try {
                        val playbackEcho = postFrames < ECHO_TAIL_FRAMES &&
                            session.gate.isPlaybackEcho(frame, reference, tailReferenceEnd)
                        if (playbackEcho) {
                            // Correlated delayed TTS must not verify itself or reach recognition.
                            frame.fill(0)
                            continuation = session.buffer.addContinuation(frame, voiced = false)
                        } else {
                            voice = session.gate.voiceContinues(frame)
                            continuation = session.buffer.addContinuation(frame, voice)
                        }
                    } catch (_: Exception) {
                        failure = CAPTURE
                    }
                }
                meter.record(cpuStart, Debug.threadCpuTimeNanos())
                currentCoroutineContext().ensureActive()
                if (failure != null) return failureNext(session, failure)
                postFrames++
                if (postFrames > TAIL_FRAMES && voice) {
                    postTailVoiced++
                }
                if (!verifiedByVoice && postTailVoiced >= requiredPostTail) {
                    verifiedByVoice = true
                }
                if (continuation == ContinuationResult.OVERFLOW) {
                    withContext(Dispatchers.Main.immediate) {
                        failOnMain(session, TIMEOUT)
                    }
                    return Next.STOP
                }
                if (!verifiedByVoice && !briefEvidence && (
                        continuation == ContinuationResult.ENDPOINT ||
                            (postTailVoiced == 0 && postFrames >= ABSENT_LIMIT_FRAMES)
                        )
                ) {
                    return withContext(Dispatchers.Main.immediate) {
                        rejectCandidate(session, ECHO, captureClosed = false)
                    }
                }
                if (continuation == ContinuationResult.ENDPOINT &&
                    (verifiedByVoice || briefEvidence)
                ) {
                    briefOnly = !verifiedByVoice
                    break
                }
            }
            if (!currentCoroutineContext().isActive) return Next.STOP
            val pcm = session.buffer.capturePcm()
            val count = session.buffer.capturedSampleCount
            if (pcm == null || count <= 0) {
                withContext(Dispatchers.Main.immediate) {
                    failOnMain(session, AUDIO_NOT_READ, latch = true)
                }
                return Next.STOP
            }

            if (route.isBluetoothRoute()) {
                val preCloseFailure = checkRouteOnly(capture)
                if (preCloseFailure != null) {
                    return failureNext(session, preCloseFailure)
                }
            }
            // Stop/release capture before recognition and publish updated VERIFYING metrics.
            val closedAt = System.nanoTime()
            try {
                capture.close()
            } catch (_: Exception) {
                return failureNext(session, CAPTURE)
            }
            val prepared = withContext(Dispatchers.Main.immediate) {
                if (!isCurrent(session)) {
                    false
                } else {
                    if (session.capture === capture) {
                        session.capture = null
                    }
                    session.aecActive = false
                    session.monitoredEnd = closedAt
                    session.stage = VERIFYING
                    emitStatus(statusFor(session, VERIFYING, null))
                    isCurrent(session)
                }
            }
            if (!prepared) return Next.STOP
            // Post-close route checks still compare the original device; any non-null rejects.
            val preFailure = checkRouteOnly(capture)
            if (preFailure != null) return failureNext(session, preFailure)
            val attempt = recognizeWatched(capture, pcm, count)
            return withContext(Dispatchers.Main.immediate) {
                handleRecognitionOnMain(session, attempt, detectionNanos, detectionMs, pauseMs, briefOnly)
            }
        } finally {
            frame.fill(0)
            session.buffer.wipe()
            session.gate.clear()
            session.shortSpeech.clear()
        }
    }

    private suspend fun recognizeWatched(
        capture: MonitorCapture,
        pcm: ShortArray,
        count: Int,
    ): RecognitionAttempt {
        var routeFailure: InterruptionFallback? = null
        var text: String? = null
        var failed = false
        var atNanos = 0L
        coroutineScope {
            val recognition = async(Dispatchers.Main.immediate) {
                try {
                    RecognitionAttempt(
                        text = recognize(appContext, listener.language, pcm, count),
                        failed = false,
                        routeFailure = null,
                        atNanos = System.nanoTime(),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    RecognitionAttempt(
                        text = null,
                        failed = true,
                        routeFailure = null,
                        atNanos = System.nanoTime(),
                    )
                }
            }
            val watcher = launch(Dispatchers.IO) {
                while (currentCoroutineContext().isActive) {
                    delay(ROUTE_WATCH_MS)
                    val failure = checkRouteOnly(capture)
                    if (failure != null) {
                        routeFailure = failure
                        recognition.cancel()
                        return@launch
                    }
                }
            }
            try {
                val result = recognition.await()
                text = result.text
                failed = result.failed
                atNanos = result.atNanos
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                atNanos = System.nanoTime()
            } finally {
                watcher.cancel()
                if (currentCoroutineContext().isActive) {
                    watcher.join()
                }
            }
        }
        if (routeFailure == null) {
            routeFailure = checkRouteOnly(capture)
        }
        return RecognitionAttempt(text, failed, routeFailure, atNanos)
    }

    private fun handleRecognitionOnMain(
        session: Session,
        attempt: RecognitionAttempt,
        detectionNanos: Long,
        detectionMs: Long,
        pauseMs: Long,
        briefOnly: Boolean,
    ): Next {
        if (!isCurrent(session)) return Next.STOP
        val routeFailure = attempt.routeFailure
        if (routeFailure != null) {
            return if (handleRouteOrFailure(session, routeFailure)) Next.RECAPTURE else Next.STOP
        }
        if (attempt.failed) {
            failOnMain(session, RECOGNIZER, latch = true)
            return Next.STOP
        }
        val text = attempt.text
        if (text == null) {
            failOnMain(session, AUDIO_NOT_READ, latch = true)
            return Next.STOP
        }
        if (text.isBlank()) {
            return rejectCandidate(session, null, captureClosed = true)
        }
        val transcriptRejected = if (briefOnly) {
            !InterruptionTranscriptVeto.allowsBriefTranscript(text, session.text)
        } else {
            InterruptionTranscriptVeto.isEcho(text, session.text)
        }
        if (transcriptRejected) {
            return rejectCandidate(session, ECHO, captureClosed = true)
        }
        val recognitionMs = elapsedMs(detectionNanos, attempt.atNanos)
        val accepted = try {
            listener.onRecognized(text, detectionMs, pauseMs, recognitionMs)
        } catch (_: Exception) {
            false
        }
        if (!isCurrent(session)) return Next.STOP
        if (accepted) {
            terminate(session, IDLE, null, resume = false, cancelJob = false)
            return Next.STOP
        }
        return rejectCandidate(session, null, captureClosed = true)
    }

    private fun referenceEndSample(anchor: TimedPosition, nowNanos: Long, size: Int): Int {
        val elapsed = (nowNanos - anchor.nanos).coerceAtLeast(0L) *
            INTERRUPTION_SAMPLE_RATE / 1_000_000_000L
        val start = anchor.positionMs.toLong() * INTERRUPTION_SAMPLE_RATE / 1_000L
        return (start + elapsed).coerceIn(0L, size.toLong()).toInt()
    }

    private fun elapsedMs(startNanos: Long, endNanos: Long): Long {
        val elapsed = endNanos - startNanos
        return if (elapsed <= 0L) 0L else elapsed / 1_000_000L
    }

    private class CpuMeter {
        private val millis = AtomicLong(CPU_UNSET)
        private var supported = true
        private var totalNanos = 0L

        fun record(startNanos: Long, endNanos: Long) {
            if (!supported) return
            if (startNanos < 0L || endNanos < 0L || endNanos < startNanos) {
                supported = false
                millis.set(CPU_UNSUPPORTED)
                return
            }
            totalNanos += endNanos - startNanos
            millis.set(totalNanos / 1_000_000L)
        }

        fun snapshotMs(): Long? = millis.get().takeIf { it >= 0L }
    }

    private class Session(val playback: ReplyPlayback, val text: String) {
        val gate = EchoGate()
        val buffer = InterruptionBuffer()
        val shortSpeech = ShortSpeechEvidence()
        var capture: MonitorCapture? = null
        var stage = IDLE
        var route: InterruptionRoute? = null
        var aecAvailable: Boolean? = null
        var aecActive: Boolean? = null
        var paused = false
        var monitoredStart = 0L
        var monitoredEnd: Long? = null
        var cpu = CpuMeter()
        var anchor = TimedPosition(0, 0L)
        var routeRestarts = 0
    }

    private data class TimedPosition(val positionMs: Int, val nanos: Long)

    private data class RecognitionAttempt(
        val text: String?,
        val failed: Boolean,
        val routeFailure: InterruptionFallback?,
        val atNanos: Long,
    )

    private enum class Next { MONITOR, RECAPTURE, STOP }
}
