package com.smithofbits.voxsmith.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Looper
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus

private const val FRAME_READ_TIMEOUT_NS = 1_000_000_000L
private const val READ_POLL_MS = 5L
private const val BUFFER_FRAMES = 4

/** Synthetic seam for the interruption monitor; [CommunicationCapture] is the Android adapter. */
internal interface MonitorCapture {
    fun open(): InterruptionStatus
    fun read(frame: ShortArray): InterruptionFallback?
    fun checkRoute(): InterruptionFallback?
    fun close()
}

private fun isBluetoothRoute(route: InterruptionRoute?): Boolean =
    route == InterruptionRoute.BLUETOOTH_SCO || route == InterruptionRoute.BLUETOOTH_LE

/** Pure recorder input report (Android device id/type only; never names or addresses). */
internal data class RecorderInput(val id: Int, val type: Int)

/** Expected and observed Bluetooth route evidence for one capture route check. */
internal data class BluetoothRouteSnapshot(
    val expectedCommunicationId: Int?,
    val expectedRoute: InterruptionRoute?,
    val expectedInputId: Int?,
    val communicationId: Int?,
    val communicationRoute: InterruptionRoute?,
    val matchingOutputId: Int?,
    val inputId: Int?,
    val inputRoute: InterruptionRoute?,
    val matchingInputId: Int?,
    val silenced: Boolean,
)

/** Pure route/fallback policy, free of Android calls so JVM tests cover route and safety rules. */
internal object CommunicationCapturePolicy {
    fun routeForDeviceType(type: Int?): InterruptionRoute? = when (type) {
        null -> null
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> InterruptionRoute.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> InterruptionRoute.SPEAKER
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> InterruptionRoute.BLUETOOTH_SCO
        AudioDeviceInfo.TYPE_BLE_HEADSET -> InterruptionRoute.BLUETOOTH_LE
        else -> InterruptionRoute.OTHER
    }

    fun initialRouteFallback(route: InterruptionRoute?): InterruptionFallback? = when (route) {
        InterruptionRoute.EARPIECE, InterruptionRoute.SPEAKER,
        InterruptionRoute.BLUETOOTH_SCO, InterruptionRoute.BLUETOOTH_LE -> null
        InterruptionRoute.OTHER -> InterruptionFallback.UNSUPPORTED
        null -> InterruptionFallback.ROUTE
    }

    /**
     * Expected IDs are optional for built-in routes, but Bluetooth requires an explicit
     * selected communication device ID plus a unique matching-profile output device.
     */
    fun openRouteFallback(
        expectedId: Int?,
        actualId: Int?,
        actualRoute: InterruptionRoute?,
        matchingOutputId: Int? = actualId,
    ): InterruptionFallback? {
        initialRouteFallback(actualRoute)?.let { return it }
        if (actualId == null) return InterruptionFallback.ROUTE
        if (expectedId != null && expectedId != actualId) return InterruptionFallback.ROUTE
        if (isBluetoothRoute(actualRoute) &&
            (expectedId == null || matchingOutputId != actualId)
        ) {
            return InterruptionFallback.ROUTE
        }
        return null
    }

    /** Requires the same supported baseline; Bluetooth profile and endpoint checks are separate. */
    fun checkCommunicationRoute(
        expectedId: Int?, expectedRoute: InterruptionRoute?,
        actualId: Int?, actualRoute: InterruptionRoute?,
    ): InterruptionFallback? {
        if (expectedId == null || !isSupportedRoute(expectedRoute)) {
            return InterruptionFallback.UNSUPPORTED
        }
        return when {
            actualId == null || actualRoute == null -> InterruptionFallback.ROUTE
            !isSupportedRoute(actualRoute) -> InterruptionFallback.UNSUPPORTED
            actualId != expectedId || actualRoute != expectedRoute -> InterruptionFallback.ROUTE
            else -> null
        }
    }

    /** Null routed device is tolerated until recording begins; afterwards it fails closed. */
    fun checkRecorderRoute(
        devicePresent: Boolean, builtInMic: Boolean,
        available: Boolean, recordingStarted: Boolean,
    ): InterruptionFallback? = when {
        !devicePresent -> if (recordingStarted) InterruptionFallback.ROUTE else null
        !builtInMic -> InterruptionFallback.UNSUPPORTED
        !available -> InterruptionFallback.ROUTE
        else -> null
    }

    fun checkRoute(
        expectedCommunicationId: Int?, expectedCommunicationRoute: InterruptionRoute?,
        actualCommunicationId: Int?, actualCommunicationRoute: InterruptionRoute?,
        recorderPresent: Boolean, recorderBuiltInMic: Boolean, recorderAvailable: Boolean,
        recordingStarted: Boolean, silenced: Boolean,
    ): InterruptionFallback? {
        checkCommunicationRoute(
            expectedCommunicationId, expectedCommunicationRoute,
            actualCommunicationId, actualCommunicationRoute,
        )?.let { return it }
        if (silenced) return InterruptionFallback.SILENCED
        return checkRecorderRoute(
            recorderPresent, recorderBuiltInMic, recorderAvailable, recordingStarted,
        )
    }

    /**
     * Resolves the post-start recorder input: routedDevice wins unless it disagrees with the
     * active recording configuration; configuration.audioDevice is only a fallback while active.
     */
    fun resolveBluetoothInput(
        routed: RecorderInput?,
        configured: RecorderInput?,
        recording: Boolean,
    ): RecorderInput? {
        if (routed != null && configured != null) {
            return if (routed.id == configured.id && routed.type == configured.type) {
                routed
            } else {
                null
            }
        }
        if (routed != null) return routed
        return if (recording) configured else null
    }

    /**
     * Strict Bluetooth check shared after start, during capture, and after close. The matching
     * profile output and input must each be unique (singleOrNull IDs), pinned, and type-matched;
     * mute/silencing takes priority over recorder input failures.
     */
    fun checkBluetoothRoute(snapshot: BluetoothRouteSnapshot): InterruptionFallback? {
        val expectedRoute = snapshot.expectedRoute
        if (!isBluetoothRoute(expectedRoute)) return InterruptionFallback.UNSUPPORTED
        if (snapshot.expectedCommunicationId == null) return InterruptionFallback.ROUTE
        return when {
            snapshot.communicationId == null || snapshot.communicationRoute == null ->
                InterruptionFallback.ROUTE
            !isSupportedRoute(snapshot.communicationRoute) -> InterruptionFallback.UNSUPPORTED
            snapshot.communicationId != snapshot.expectedCommunicationId ||
                snapshot.communicationRoute != expectedRoute -> InterruptionFallback.ROUTE
            snapshot.matchingOutputId != snapshot.communicationId ->
                InterruptionFallback.ROUTE
            snapshot.silenced -> InterruptionFallback.SILENCED
            snapshot.inputRoute != expectedRoute -> if (snapshot.inputRoute == null) {
                InterruptionFallback.ROUTE
            } else {
                InterruptionFallback.UNSUPPORTED
            }
            snapshot.inputId == null -> InterruptionFallback.ROUTE
            snapshot.expectedInputId != null &&
                snapshot.expectedInputId != snapshot.inputId -> InterruptionFallback.ROUTE
            snapshot.matchingInputId != snapshot.inputId -> InterruptionFallback.ROUTE
            else -> null
        }
    }

    private fun isSupportedRoute(route: InterruptionRoute?): Boolean =
        route == InterruptionRoute.EARPIECE || route == InterruptionRoute.SPEAKER ||
            isBluetoothRoute(route)
}

/**
 * Playback-only, privacy-sensitive Android capture for natural interruption.
 *
 * `VOICE_COMMUNICATION`, AEC/NS armed before start (never AGC), availability and activation
 * reported separately; routes are only observed, never selected. Built-in earpiece/speaker
 * routes are supported as before, and Bluetooth SCO/LE only with an explicit selected
 * expected device ID plus unique matching-profile input and communication output; device
 * names and addresses are never read. [open]/[read] run off Main; [read] is bounded nonblocking
 * polling with short sleeps and no lock across waits or binder calls. [close] may race from
 * Main: it prevents any later start, stops at most once, and releases recorder/effects exactly
 * once. After a normal close [checkRoute] still compares the stored baseline (including the
 * pinned Bluetooth input and mute for Bluetooth) with the current platform devices
 * (ROUTE/UNSUPPORTED/SILENCED/null); before open or after a failed open it returns CAPTURE.
 * No PCM or device identifiers are written to disk or logs.
 */
internal class CommunicationCapture(
    context: Context,
    private val expectedDeviceId: Int? = null,
) : MonitorCapture {
    private val appContext = context.applicationContext ?: context
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val lock = Any()
    private val startLock = Any()
    private var lifecycle = Lifecycle.NEW
    private var session: Session? = null

    override fun open(): InterruptionStatus {
        if (onMainThread()) return unavailableStatus(null, null, null, InterruptionFallback.CAPTURE)
        val created = synchronized(lock) {
            if (lifecycle != Lifecycle.NEW) {
                return unavailableStatus(
                    session?.route, null, null, InterruptionFallback.CAPTURE,
                )
            }
            Session().also {
                it.uses = 1
                session = it
                lifecycle = Lifecycle.OPENING
            }
        }

        var route: InterruptionRoute? = null
        var aecAvailable: Boolean? = null
        var aecActive: Boolean? = null
        var failure = InterruptionFallback.CAPTURE
        var opened: InterruptionStatus? = null
        try {
            if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) throw OpenAbort(InterruptionFallback.CAPTURE)
            val manager = audioManager ?: throw OpenAbort(InterruptionFallback.UNSUPPORTED)
            val communication = readCommunication(manager)
            route = communication.route
            synchronized(lock) {
                created.route = route
                created.communicationDeviceId = communication.id
            }
            CommunicationCapturePolicy.openRouteFallback(
                expectedId = expectedDeviceId,
                actualId = communication.id,
                actualRoute = route,
                matchingOutputId = communication.matchingOutputId,
            )?.let { throw OpenAbort(it) }
            if (isClosed(created)) throw OpenAbort(InterruptionFallback.CAPTURE)
            val preStartBluetoothInputId = if (isBluetoothRoute(route)) {
                if (isBluetoothSilenced(manager)) {
                    throw OpenAbort(InterruptionFallback.SILENCED)
                }
                matchingInputId(manager, route)
                    ?: throw OpenAbort(InterruptionFallback.ROUTE)
            } else {
                null
            }
            val minBufferSize = runCatching {
                AudioRecord.getMinBufferSize(
                    INTERRUPTION_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            }.getOrDefault(-1)
            if (minBufferSize <= 0) throw OpenAbort(InterruptionFallback.UNSUPPORTED)
            val recorder = try {
                buildRecorder(minBufferSize)
            } catch (_: SecurityException) {
                throw OpenAbort(InterruptionFallback.CAPTURE)
            } catch (_: Exception) {
                throw OpenAbort(InterruptionFallback.UNSUPPORTED)
            }
            synchronized(lock) { created.recorder = recorder }
            if (isClosed(created)) throw OpenAbort(InterruptionFallback.CAPTURE)
            if (!runCatching { recorder.state == AudioRecord.STATE_INITIALIZED }.getOrDefault(false)) {
                throw OpenAbort(InterruptionFallback.UNSUPPORTED)
            }
            // Arm echo/noise processing before start so the first buffered frame is processed.
            aecAvailable = configureEffects(created, recorder)
            if (isClosed(created)) throw OpenAbort(InterruptionFallback.CAPTURE)

            // Serialize start with close only around the unavoidable start; close cannot
            // return while a later startRecording is still possible.
            val started = synchronized(startLock) {
                val allowed = synchronized(lock) {
                    !created.closed && created.recorder === recorder
                }
                if (!allowed) {
                    false
                } else {
                    try {
                        startRecorder(recorder)
                        synchronized(lock) { created.recordingStarted = true }
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            }
            if (!started) throw OpenAbort(InterruptionFallback.CAPTURE)
            if (!runCatching {
                    recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                }.getOrDefault(false)
            ) throw OpenAbort(InterruptionFallback.CAPTURE)
            aecActive = verifyEffects(created)
            if (isBluetoothRoute(route)) {
                val check = checkBluetoothCapture(
                    manager = manager,
                    recorder = recorder,
                    expectedCommunicationId = communication.id,
                    expectedRoute = route,
                    expectedInputId = preStartBluetoothInputId,
                )
                if (isClosed(created)) throw OpenAbort(InterruptionFallback.CAPTURE)
                if (check.failure != null) throw OpenAbort(check.failure)
                if (!check.recording) throw OpenAbort(InterruptionFallback.CAPTURE)
                synchronized(lock) { created.inputDeviceId = check.inputId }
            } else {
                val routed = runCatching { recorder.routedDevice }.getOrNull()
                if (routed != null && !isBuiltInMic(routed.type)) {
                    throw OpenAbort(InterruptionFallback.UNSUPPORTED)
                }
            }
            val status = synchronized(lock) {
                if (created.closed) {
                    lifecycle = Lifecycle.CLOSED
                    null
                } else {
                    lifecycle = Lifecycle.OPEN
                    created.opened = true
                    InterruptionStatus(
                        stage = InterruptionStage.MONITORING,
                        route = route,
                        aecAvailable = aecAvailable,
                        aecActive = aecActive,
                    )
                }
            }
            if (status == null) failure = InterruptionFallback.CAPTURE else opened = status
        } catch (abort: OpenAbort) {
            failure = abort.fallback
        } catch (_: Exception) {
            failure = InterruptionFallback.CAPTURE
        } finally {
            if (opened == null) {
                synchronized(lock) {
                    created.closed = true
                    if (session === created) lifecycle = Lifecycle.CLOSED
                }
            }
            releaseUse(created)
        }

        val status = opened
        if (status != null) {
            if (!isClosed(created)) return status
            failure = InterruptionFallback.CAPTURE
            synchronized(lock) { created.opened = false }
        }
        return unavailableStatus(route, aecAvailable, aecActive, failure)
    }

    override fun read(frame: ShortArray): InterruptionFallback? {
        if (frame.size != INTERRUPTION_FRAME_SAMPLES || onMainThread()) {
            return failFrame(frame, InterruptionFallback.CAPTURE)
        }
        val use = acquireOpen() ?: return failFrame(frame, InterruptionFallback.CAPTURE)
        val deadline = System.nanoTime() + FRAME_READ_TIMEOUT_NS
        var filled = 0
        try {
            while (filled < frame.size) {
                if (isClosed(use.session)) return failFrame(frame, InterruptionFallback.CAPTURE)
                val remaining = frame.size - filled
                val count = try {
                    use.recorder.read(frame, filled, remaining, AudioRecord.READ_NON_BLOCKING)
                } catch (_: Exception) {
                    return failFrame(frame, InterruptionFallback.CAPTURE)
                }
                when {
                    count > remaining || count < 0 ->
                        return failFrame(frame, InterruptionFallback.CAPTURE)
                    count > 0 -> filled += count
                    else -> {
                        val remainingNs = deadline - System.nanoTime()
                        if (remainingNs <= 0L) {
                            return failFrame(frame, InterruptionFallback.TIMEOUT)
                        }
                        try {
                            Thread.sleep(minOf(READ_POLL_MS, maxOf(1L, remainingNs / 1_000_000L)))
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return failFrame(frame, InterruptionFallback.CAPTURE)
                        }
                    }
                }
            }
            return if (isClosed(use.session)) failFrame(frame, InterruptionFallback.CAPTURE) else null
        } finally {
            releaseUse(use.session)
        }
    }

    override fun checkRoute(): InterruptionFallback? {
        val use = acquireOpen() ?: return checkClosedRoute()
        return try { checkOpenRoute(use) } finally { releaseUse(use.session) }
    }

    override fun close() {
        var stop: AudioRecord? = null
        var stoppingSession: Session? = null
        var disposal: Disposal? = null
        synchronized(startLock) {
            synchronized(lock) {
                val current = session
                if (current != null) {
                    current.closed = true
                    lifecycle = Lifecycle.CLOSED
                    disposal = claimDisposalLocked(current)
                    if (disposal == null) {
                        stop = takeStopLocked(current)
                        if (stop != null) {
                            current.stopInFlight = true
                            stoppingSession = current
                        }
                    }
                } else if (lifecycle == Lifecycle.NEW) {
                    lifecycle = Lifecycle.CLOSED
                }
            }
        }
        val recorder = stop
        if (recorder != null) {
            runCatching { recorder.stop() }
            val ready = stoppingSession?.let { pending ->
                synchronized(lock) {
                    pending.stopInFlight = false
                    claimDisposalLocked(pending)
                }
            }
            ready?.let { dispose(it) }
        }
        disposal?.let { dispose(it) }
    }

    private fun configureEffects(session: Session, recorder: AudioRecord): Boolean {
        val audioSessionId = runCatching { recorder.audioSessionId }.getOrDefault(0)
        val aecAvailable = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
        if (audioSessionId == 0) return aecAvailable
        if (aecAvailable) {
            runCatching { AcousticEchoCanceler.create(audioSessionId) }.getOrNull()?.let { aec ->
                if (runCatching { aec.setEnabled(true) }.isSuccess) {
                    synchronized(lock) { session.aec = aec }
                } else {
                    runCatching { aec.release() }
                }
            }
        }
        if (runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)) {
            runCatching { NoiseSuppressor.create(audioSessionId) }.getOrNull()?.let { suppressor ->
                if (runCatching { suppressor.setEnabled(true) }.isSuccess) {
                    synchronized(lock) { session.noiseSuppressor = suppressor }
                } else {
                    runCatching { suppressor.release() }
                }
            }
        }
        return aecAvailable
    }

    /** Verifies each effect's actual enabled state after start; returns AEC activation. */
    private fun verifyEffects(session: Session): Boolean {
        val aec = synchronized(lock) { session.aec }
        val aecActive = aec?.let { runCatching { it.getEnabled() }.getOrDefault(false) } ?: false
        if (aec != null && !aecActive) {
            synchronized(lock) { if (session.aec === aec) session.aec = null }
            runCatching { aec.release() }
        }
        synchronized(lock) { session.noiseSuppressor }?.let { suppressor ->
            if (!runCatching { suppressor.getEnabled() }.getOrDefault(false)) {
                synchronized(lock) {
                    if (session.noiseSuppressor === suppressor) session.noiseSuppressor = null
                }
                runCatching { suppressor.release() }
            }
        }
        return aecActive
    }

    private fun checkOpenRoute(use: OpenUse): InterruptionFallback? {
        return try {
            if (isClosed(use.session)) {
                checkClosedRoute()
            } else if (isBluetoothRoute(use.route)) {
                val manager = audioManager ?: return InterruptionFallback.UNSUPPORTED
                val check = checkBluetoothCapture(
                    manager = manager,
                    recorder = use.recorder,
                    expectedCommunicationId = use.communicationDeviceId,
                    expectedRoute = use.route,
                    expectedInputId = use.inputDeviceId,
                )
                when {
                    isClosed(use.session) -> checkClosedRoute()
                    check.failure != null -> check.failure
                    !check.recording -> InterruptionFallback.CAPTURE
                    else -> null
                }
            } else {
                val manager = audioManager ?: return InterruptionFallback.UNSUPPORTED
                val communication = runCatching { manager.communicationDevice }.getOrNull()
                val configuration = runCatching {
                    use.recorder.activeRecordingConfiguration
                }.getOrNull()
                val silenced = runCatching { configuration?.isClientSilenced == true }
                    .getOrDefault(false) || runCatching { manager.isMicrophoneMute }.getOrDefault(false)
                val recorderDevice = runCatching { use.recorder.routedDevice }.getOrNull()
                    ?: runCatching { configuration?.audioDevice }.getOrNull()
                val available = recorderDevice != null && runCatching {
                    manager.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                        it.id == recorderDevice.id && it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
                    }
                }.getOrDefault(false)
                val recording = runCatching {
                    use.recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                }.getOrDefault(false)
                val routeFailure = CommunicationCapturePolicy.checkRoute(
                    use.communicationDeviceId, use.route, communication?.id,
                    CommunicationCapturePolicy.routeForDeviceType(communication?.type),
                    recorderDevice != null, isBuiltInMic(recorderDevice?.type), available,
                    use.recordingStarted, silenced,
                )
                when {
                    isClosed(use.session) -> checkClosedRoute()
                    routeFailure != null -> routeFailure
                    !recording -> InterruptionFallback.CAPTURE
                    else -> null
                }
            }
        } catch (_: Exception) {
            if (isClosed(use.session)) checkClosedRoute() else InterruptionFallback.CAPTURE
        }
    }

    /** After normal close, compare the stored baseline and pinned Bluetooth input availability. */
    private fun checkClosedRoute(): InterruptionFallback? {
        val baseline = synchronized(lock) {
            val current = session
            if (lifecycle == Lifecycle.CLOSED && current != null && current.opened) {
                ClosedBaseline(
                    current.communicationDeviceId,
                    current.route,
                    current.inputDeviceId,
                )
            } else {
                null
            }
        } ?: return InterruptionFallback.CAPTURE
        val manager = audioManager ?: return InterruptionFallback.UNSUPPORTED
        val communication = readCommunication(manager)
        if (!isBluetoothRoute(baseline.route)) {
            return CommunicationCapturePolicy.checkCommunicationRoute(
                baseline.communicationId, baseline.route,
                communication.id, communication.route,
            )
        }
        return CommunicationCapturePolicy.checkBluetoothRoute(
            BluetoothRouteSnapshot(
                expectedCommunicationId = baseline.communicationId,
                expectedRoute = baseline.route,
                expectedInputId = baseline.inputId,
                communicationId = communication.id,
                communicationRoute = communication.route,
                matchingOutputId = communication.matchingOutputId,
                inputId = baseline.inputId,
                inputRoute = baseline.route,
                matchingInputId = matchingInputId(manager, baseline.route),
                silenced = isBluetoothSilenced(manager),
            ),
        )
    }

    private fun acquireOpen(): OpenUse? = synchronized(lock) {
        val current = session
        val recorder = current?.recorder
        if (lifecycle != Lifecycle.OPEN || current == null || current.closed || recorder == null) {
            null
        } else {
            current.uses += 1
            OpenUse(
                current, recorder, current.communicationDeviceId,
                current.route, current.inputDeviceId, current.recordingStarted,
            )
        }
    }

    private fun readCommunication(manager: AudioManager): CommunicationSnapshot {
        val device = runCatching { manager.communicationDevice }.getOrNull()
        val route = CommunicationCapturePolicy.routeForDeviceType(device?.type)
        val matchingOutputId = if (isBluetoothRoute(route)) {
            matchingBluetoothId(
                runCatching { manager.getAvailableCommunicationDevices() }.getOrNull(),
                route,
            )
        } else {
            null
        }
        return CommunicationSnapshot(device?.id, route, matchingOutputId)
    }

    /** Shared strict check for Bluetooth after start, during capture, and after close. */
    private fun checkBluetoothCapture(
        manager: AudioManager,
        recorder: AudioRecord,
        expectedCommunicationId: Int?,
        expectedRoute: InterruptionRoute?,
        expectedInputId: Int?,
    ): BluetoothCaptureCheck {
        val communication = readCommunication(manager)
        val configurationResult = runCatching { recorder.activeRecordingConfiguration }
        val configuration = configurationResult.getOrNull()
        val routed = runCatching { recorder.routedDevice }.getOrNull()
        val configured = runCatching { configuration?.audioDevice }.getOrNull()
        val recording = runCatching {
            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        val input = CommunicationCapturePolicy.resolveBluetoothInput(
            routed = routed?.let { RecorderInput(it.id, it.type) },
            configured = configured?.let { RecorderInput(it.id, it.type) },
            recording = recording,
        )
        val failure = CommunicationCapturePolicy.checkBluetoothRoute(
            BluetoothRouteSnapshot(
                expectedCommunicationId = expectedCommunicationId,
                expectedRoute = expectedRoute,
                expectedInputId = expectedInputId,
                communicationId = communication.id,
                communicationRoute = communication.route,
                matchingOutputId = communication.matchingOutputId,
                inputId = input?.id,
                inputRoute = input?.let {
                    CommunicationCapturePolicy.routeForDeviceType(it.type)
                },
                matchingInputId = matchingInputId(manager, expectedRoute),
                silenced = isBluetoothSilenced(
                    manager,
                    configuration,
                    configurationResult.isFailure,
                ),
            ),
        )
        return BluetoothCaptureCheck(failure, input?.id, recording)
    }

    private fun matchingBluetoothId(
        devices: List<AudioDeviceInfo>?,
        route: InterruptionRoute?,
    ): Int? {
        if (!isBluetoothRoute(route)) return null
        return devices
            ?.singleOrNull {
                CommunicationCapturePolicy.routeForDeviceType(it.type) == route
            }
            ?.id
    }

    private fun matchingInputId(manager: AudioManager, route: InterruptionRoute?): Int? =
        matchingBluetoothId(
            runCatching {
                manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            }.getOrNull()?.asList(),
            route,
        )

    /** Bluetooth privacy checks fail closed if the platform getters throw. */
    private fun isBluetoothSilenced(
        manager: AudioManager,
        configuration: AudioRecordingConfiguration? = null,
        configurationFailed: Boolean = false,
    ): Boolean {
        val clientSilenced = if (configurationFailed) {
            true
        } else {
            runCatching { configuration?.isClientSilenced == true }.getOrDefault(true)
        }
        val systemMuted = runCatching { manager.isMicrophoneMute }.getOrDefault(true)
        return clientSilenced || systemMuted
    }

    private fun releaseUse(session: Session) {
        val disposal = synchronized(lock) {
            if (session.uses > 0) session.uses -= 1
            claimDisposalLocked(session)
        }
        disposal?.let { dispose(it) }
    }

    private fun claimDisposalLocked(session: Session): Disposal? {
        if (!session.closed || session.uses > 0 || session.stopInFlight || session.disposed) {
            return null
        }
        session.disposed = true
        val recorder = session.recorder
        val disposal = Disposal(
            recorder, takeStopLocked(session),
            session.aec, session.noiseSuppressor,
        )
        session.recorder = null
        session.aec = null
        session.noiseSuppressor = null
        return disposal
    }

    private fun takeStopLocked(session: Session): AudioRecord? {
        val recorder = session.recorder ?: return null
        if (!session.recordingStarted || session.stopCalled) return null
        session.stopCalled = true
        return recorder
    }

    private fun dispose(disposal: Disposal) {
        disposal.stopRecorder?.let { runCatching { it.stop() } }
        disposal.aec?.let { runCatching { it.release() } }
        disposal.noiseSuppressor?.let { runCatching { it.release() } }
        disposal.recorder?.let { runCatching { it.release() } }
    }

    private fun isClosed(session: Session): Boolean = synchronized(lock) { session.closed }

    private fun failFrame(frame: ShortArray, fallback: InterruptionFallback): InterruptionFallback {
        frame.fill(0.toShort())
        return fallback
    }

    @SuppressLint("MissingPermission")
    private fun buildRecorder(minBufferSize: Int): AudioRecord {
        val frameBytes = INTERRUPTION_FRAME_SAMPLES * 2
        val minimum = maxOf(minBufferSize, frameBytes * BUFFER_FRAMES)
        val bufferBytes = ((minimum + frameBytes - 1) / frameBytes) * frameBytes
        return AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(INTERRUPTION_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .setPrivacySensitive(true)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder(recorder: AudioRecord) {
        recorder.startRecording()
    }

    private fun unavailableStatus(
        route: InterruptionRoute?, aecAvailable: Boolean?, aecActive: Boolean?,
        fallback: InterruptionFallback,
    ): InterruptionStatus = InterruptionStatus(
        stage = InterruptionStage.UNAVAILABLE, route = route,
        aecAvailable = aecAvailable, aecActive = aecActive, fallback = fallback,
    )

    private fun isBuiltInMic(type: Int?): Boolean = type == AudioDeviceInfo.TYPE_BUILTIN_MIC
    private fun onMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private enum class Lifecycle { NEW, OPENING, OPEN, CLOSED }

    private data class CommunicationSnapshot(
        val id: Int?,
        val route: InterruptionRoute?,
        val matchingOutputId: Int?,
    )

    private data class BluetoothCaptureCheck(
        val failure: InterruptionFallback?,
        val inputId: Int?,
        val recording: Boolean,
    )

    private data class ClosedBaseline(
        val communicationId: Int?,
        val route: InterruptionRoute?,
        val inputId: Int?,
    )

    private class Session {
        var uses = 0
        var closed = false
        var disposed = false
        var opened = false
        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var noiseSuppressor: NoiseSuppressor? = null
        var route: InterruptionRoute? = null
        var communicationDeviceId: Int? = null
        var inputDeviceId: Int? = null
        var recordingStarted = false
        var stopCalled = false
        var stopInFlight = false
    }

    private data class OpenUse(
        val session: Session,
        val recorder: AudioRecord,
        val communicationDeviceId: Int?,
        val route: InterruptionRoute?,
        val inputDeviceId: Int?,
        val recordingStarted: Boolean,
    )

    private class Disposal(
        val recorder: AudioRecord?,
        val stopRecorder: AudioRecord?,
        val aec: AcousticEchoCanceler?,
        val noiseSuppressor: NoiseSuppressor?,
    )

    private class OpenAbort(val fallback: InterruptionFallback) : Exception()
}
