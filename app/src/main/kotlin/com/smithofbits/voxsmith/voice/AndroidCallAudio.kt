package com.smithofbits.voxsmith.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.smithofbits.voxsmith.core.CallAudio
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Routes call audio through MODE_IN_COMMUNICATION and the platform communication-device API,
 * holds transient call-duration audio focus, and fails closed if focus or an active external
 * route is lost. Labels are derived from device type only; no Bluetooth name/address is read.
 */
class AndroidCallAudio(context: Context) : CallAudio {
    private val appContext = context.applicationContext ?: context
    private val audioManager: AudioManager? =
        appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }

    private val _routes = MutableStateFlow<List<Route>>(emptyList())
    override val routes: StateFlow<List<Route>> = _routes.asStateFlow()

    private val _selected = MutableStateFlow<Int?>(null)
    override val selected: StateFlow<Int?> = _selected.asStateFlow()

    private var selectedExternal = false
    private var defaultRouteResetPending = false
    private var nextAcquisitionId = 0L
    private var activeAcquisitionId = 0L
    private var acquired = false
    private var lossHandled = false
    private var onLostCallback: (() -> Unit)? = null
    private var onPauseCallback: (() -> Unit)? = null
    private var modeOwned = false
    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var communicationDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null
    private var microphoneMuteReceiver: BroadcastReceiver? = null
    private var activeExternalDeviceId: Int? = null
    private var routeWaiter: PlaybackRouteWaiter? = null

    /**
     * Set by the app owner to handle an active-playback Bluetooth-headset fallback. The block
     * either re-requests the same target once and returns only after positive confirmation, or
     * throws terminal failure without a route request for the missing-availability guard. False
     * means no active playback handled it and existing external-loss policy continues.
     */
    internal var onBluetoothFallback: ((suspend () -> Unit) -> Boolean)? = null

    private val communicationAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        refreshRoutes()
    }

    internal suspend fun beforePlayback(): Unit {
        val manager = audioManager ?: throw VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
        val acquisitionId = activeAcquisitionId
        if (acquisitionId == 0L || focusRequest == null || !isCurrent(acquisitionId)) {
            throw VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
        }
        if (routeWaiter != null) throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
        val waiter = PlaybackRouteWaiter()
        routeWaiter = waiter
        try {
            val ready = waiter.reconcile(playbackRouteAccess(manager, acquisitionId))
            trackActualExternal(ready.actual)
        } finally {
            if (routeWaiter === waiter) routeWaiter = null
        }
    }

    private fun playbackRouteAccess(
        manager: AudioManager,
        acquisitionId: Long,
        bluetoothHeadsetTargetId: Int? = null,
    ): PlaybackRouteAccess = object : PlaybackRouteAccess {
        override fun snapshot(awaitingTarget: AudioRoute?): PlaybackRouteSnapshot =
            readPlaybackRouteSnapshot(
                manager = manager,
                acquisitionId = acquisitionId,
                awaitingTarget = awaitingTarget,
                bluetoothHeadsetTargetId = bluetoothHeadsetTargetId,
            )

        override fun requestSwitch(target: AudioRoute): RouteSwitchResult =
            requestPlaybackRouteSwitch(manager, target)

        override fun clearBuiltInRoute(): Boolean {
            _selected.value = null
            selectedExternal = false
            val cleared = clearRouteDevice(manager)
            defaultRouteResetPending = !cleared
            return cleared
        }
    }

    private suspend fun confirmBluetoothFallback(
        acquisitionId: Long,
        target: AudioRoute,
    ) {
        val manager = audioManager ?: throw VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
        if (!isCurrent(acquisitionId) || focusRequest == null) {
            throw VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
        }
        if (routeWaiter != null) throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
        val waiter = PlaybackRouteWaiter()
        routeWaiter = waiter
        try {
            val ready = waiter.reconcilePinned(
                playbackRouteAccess(manager, acquisitionId, target.id),
                target,
            )
            trackActualExternal(ready.actual)
        } finally {
            if (routeWaiter === waiter) routeWaiter = null
        }
    }

    private fun readPlaybackRouteSnapshot(
        manager: AudioManager,
        acquisitionId: Long,
        awaitingTarget: AudioRoute?,
        bluetoothHeadsetTargetId: Int? = null,
    ): PlaybackRouteSnapshot {
        if (activeAcquisitionId != acquisitionId || focusRequest == null ||
            !isCurrent(acquisitionId)
        ) {
            throw VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
        }
        if (runCatching { manager.isMicrophoneMute }.getOrDefault(true)) {
            throw VoiceFailure(MICROPHONE_MUTED_MESSAGE)
        }
        val frameworkIdle = checkAndRestorePlaybackMode(manager)
        if (defaultRouteResetPending) {
            if (_selected.value == null && !clearRouteDevice(manager)) {
                throw VoiceFailure("Call audio couldn't reset to the default route. Try again.")
            }
            defaultRouteResetPending = false
        }
        val actual = currentRouteDevice(manager)
        val preference = currentPreference()
        val activeExternal = activeExternalDeviceId
        val needsAvailability = bluetoothHeadsetTargetId != null ||
            needsPlaybackAvailability(
                preference, actual, activeExternal, frameworkIdle, awaitingTarget
            )
        val availableDevices = if (needsAvailability) {
            availableCommunicationDevices(manager)
        } else {
            null
        }
        var available = availableDevices?.map { it.toAudioRoute() }
        if (bluetoothHeadsetTargetId != null &&
            availableDevices?.any {
                it.id == bluetoothHeadsetTargetId && isBluetoothHeadsetDeviceType(it.type)
            } != true
        ) {
            available = available?.filterNot { it.id == bluetoothHeadsetTargetId }
        }
        return PlaybackRouteSnapshot(
            preference = preference,
            actual = actual,
            activeExternalId = activeExternal,
            frameworkIdle = frameworkIdle,
            available = available,
        )
    }

    private fun checkAndRestorePlaybackMode(manager: AudioManager): Boolean {
        val mode = runCatching { manager.mode }.getOrElse {
            throw VoiceFailure("Call audio couldn't check the call audio mode. Try again.")
        }
        val frameworkIdle = when {
            mode == AudioManager.MODE_IN_COMMUNICATION -> false
            mode == AudioManager.MODE_NORMAL -> true
            isTelephonyOrCallMode(mode) -> throw VoiceFailure(
                "Call audio is unavailable during a phone call. End it and try again."
            )
            else -> throw VoiceFailure("Call audio mode was changed by the system. Try again.")
        }
        if (frameworkIdle) {
            val restored = runCatching {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                manager.mode
            }.getOrNull()
            modeOwned = true
            if (restored != AudioManager.MODE_IN_COMMUNICATION) {
                val message = if (isTelephonyOrCallMode(restored ?: -1)) {
                    "Call audio is unavailable during a phone call. End it and try again."
                } else {
                    "Call audio couldn't restore the call audio mode. Try again."
                }
                throw VoiceFailure(message)
            }
        }
        return frameworkIdle
    }

    private fun requestPlaybackRouteSwitch(
        manager: AudioManager,
        target: AudioRoute,
    ): RouteSwitchResult {
        val device = availableCommunicationDevices(manager)
            ?.firstOrNull { it.id == target.id }
            ?: return RouteSwitchResult.UNAVAILABLE
        val accepted = runCatching { manager.setCommunicationDevice(device) }
            .getOrDefault(false)
        return if (accepted) {
            RouteSwitchResult.ACCEPTED
        } else {
            RouteSwitchResult.REJECTED
        }
    }

    private fun needsPlaybackAvailability(
        preference: AudioRoute?,
        actual: AudioRoute?,
        activeExternalId: Int?,
        frameworkIdle: Boolean,
        awaitingTarget: AudioRoute?,
    ): Boolean =
        awaitingTarget != null ||
            (preference != null && actual?.id != preference.id) ||
            (activeExternalId != null && actual?.id != activeExternalId &&
                (actual?.kind == AudioRouteKind.EXTERNAL ||
                    (frameworkIdle && preference?.kind == AudioRouteKind.EXTERNAL)))

    override fun acquire(onLost: () -> Unit) {
        acquireInternal(onLost, onLost)
    }

    override fun acquireWithPause(onLost: () -> Unit, onPause: () -> Unit) {
        acquireInternal(onLost, onPause)
    }

    private fun acquireInternal(onLost: () -> Unit, onPause: () -> Unit) {
        cancelRouteWait()
        if (acquired) releaseInternal()
        val manager = audioManager ?: throw VoiceFailure(
            "Call audio isn't available on this device."
        )
        val mode = try {
            manager.mode
        } catch (e: Exception) {
            throw VoiceFailure("Call audio couldn't start. Check audio settings and try again.")
        }
        if (isTelephonyOrCallMode(mode)) {
            throw VoiceFailure("Call audio is unavailable during a phone call. End it and try again.")
        }
        if (runCatching { manager.isMicrophoneMute }.getOrDefault(true)) {
            throw VoiceFailure(MICROPHONE_MUTED_MESSAGE)
        }

        val acquisitionId = ++nextAcquisitionId
        activeAcquisitionId = acquisitionId
        lossHandled = false
        onLostCallback = onLost
        onPauseCallback = onPause

        val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            if (isCurrent(acquisitionId)) {
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_GAIN -> Unit
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> handlePause(acquisitionId)
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        val currentMode = runCatching { manager.mode }.getOrNull()
                        if (currentMode != null && isTelephonyOrCallMode(currentMode)) {
                            handlePause(acquisitionId)
                        } else {
                            handleLoss(acquisitionId)
                        }
                    }
                    else -> handleLoss(acquisitionId)
                }
            }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(communicationAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()

        try {
            val focusResult = manager.requestAudioFocus(request)
            if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                throw VoiceFailure(
                    "Call audio couldn't start because another app is using audio. End it and try again."
                )
            }
            focusRequest = request
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            modeOwned = true
            acquired = true
            _selected.value = null
            selectedExternal = false
            defaultRouteResetPending = false
            activeExternalDeviceId = null

            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (isCurrent(acquisitionId)) {
                        refreshRoutes()
                        scheduleRouteWake()
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    handleDevicesRemoved(acquisitionId, removedDevices)
                }
            }
            deviceCallback = callback
            manager.registerAudioDeviceCallback(callback, mainHandler)

            val listener = AudioManager.OnCommunicationDeviceChangedListener {
                handleCommunicationDeviceChanged(acquisitionId)
            }
            communicationDeviceListener = listener
            manager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)

            val modeListener = AudioManager.OnModeChangedListener { changedMode ->
                if (modeChangedListener != null && isCurrent(acquisitionId)) {
                    if (isTelephonyOrCallMode(changedMode)) {
                        handlePause(acquisitionId)
                    } else {
                        scheduleRouteWake()
                    }
                }
            }
            modeChangedListener = modeListener
            manager.addOnModeChangedListener(mainExecutor, modeListener)

            val muteReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != AudioManager.ACTION_MICROPHONE_MUTE_CHANGED) return
                    if (microphoneMuteReceiver == null || !isCurrent(acquisitionId)) return
                    // Any genuine active-call change fails closed, including unmute/privacy
                    // toggles that isMicrophoneMute does not expose; never auto-resume.
                    handlePause(acquisitionId)
                }
            }
            microphoneMuteReceiver = muteReceiver
            val muteFilter = IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED)
            appContext.registerReceiver(
                muteReceiver,
                muteFilter,
                null,
                mainHandler,
                Context.RECEIVER_NOT_EXPORTED,
            )

            val observedMode = try {
                manager.mode
            } catch (e: Exception) {
                throw VoiceFailure("Call audio couldn't start. Check audio settings and try again.")
            }
            if (isTelephonyOrCallMode(observedMode)) {
                throw VoiceFailure("Call audio is unavailable during a phone call. End it and try again.")
            }

            refreshRoutes()
            activeExternalDeviceId = currentExternalDeviceId(manager)
        } catch (e: Exception) {
            if (activeAcquisitionId == acquisitionId) {
                activeAcquisitionId = 0L
                lossHandled = true
                restoreResources(clearDevice = false)
            }
            val failure = e as? VoiceFailure
                ?: VoiceFailure("Call audio couldn't start. Check audio settings and try again.")
            throw failure
        }
    }

    override fun select(id: Int?): Boolean {
        val manager = audioManager ?: return false
        if (!acquired || lossHandled) return false

        val previousSelected = _selected.value
        val previousSelectedExternal = selectedExternal
        val previousExternal = activeExternalDeviceId

        if (id == null) {
            _selected.value = null
            selectedExternal = false
            if (!clearRouteDevice(manager)) {
                _selected.value = previousSelected
                selectedExternal = previousSelectedExternal
                activeExternalDeviceId = previousExternal
                return false
            }
            defaultRouteResetPending = false
            // Returning to the default route can still leave an external route active;
            // keep tracking it so a later disconnect still triggers onLost.
            val current = currentRouteDevice(manager)
            activeExternalDeviceId = when {
                current != null ->
                    current.id.takeIf { current.kind == AudioRouteKind.EXTERNAL }
                previousExternal != null &&
                    isCommunicationDeviceAvailable(manager, previousExternal) -> previousExternal
                else -> null
            }
            refreshRoutes()
            routeWaiter?.onManualSelection(null)
            scheduleRouteWake()
            return true
        }

        val device = try {
            manager.getAvailableCommunicationDevices().firstOrNull { it.id == id }
        } catch (e: Exception) {
            null
        }
        if (device == null) {
            return false
        }

        val selectedIsExternal = isExternalDeviceType(device.type)
        _selected.value = id
        selectedExternal = selectedIsExternal
        activeExternalDeviceId = if (selectedIsExternal) previousExternal else null
        val accepted = runCatching { manager.setCommunicationDevice(device) }.getOrDefault(false)
        if (!accepted) {
            _selected.value = previousSelected
            selectedExternal = previousSelectedExternal
            activeExternalDeviceId = previousExternal
            return false
        }
        defaultRouteResetPending = false
        routeWaiter?.onManualSelection(device.toAudioRoute())
        scheduleRouteWake()
        return true
    }

    override fun release() {
        releaseInternal()
    }

    private fun releaseInternal() {
        cancelRouteWait()
        val hadResources = acquired || focusRequest != null || deviceCallback != null ||
            communicationDeviceListener != null || modeOwned ||
            modeChangedListener != null || microphoneMuteReceiver != null
        // Invalidate queued callbacks before touching shared audio state.
        activeAcquisitionId = 0L
        lossHandled = true
        if (!hadResources) {
            _selected.value = null
            selectedExternal = false
            defaultRouteResetPending = false
            activeExternalDeviceId = null
            onLostCallback = null
            onPauseCallback = null
            return
        }
        restoreResources(clearDevice = true)
        refreshRoutes()
    }

    private fun handleLoss(acquisitionId: Long) {
        if (!isCurrent(acquisitionId)) return
        lossHandled = true
        val callback = onLostCallback
        onLostCallback = null
        onPauseCallback = null
        try {
            // Let the caller stop local speech/audio while the selected route is still intact.
            callback?.invoke()
        } finally {
            if (activeAcquisitionId == acquisitionId) {
                restoreResources(clearDevice = true)
                refreshRoutes()
            }
        }
    }

    private fun handlePause(acquisitionId: Long) {
        if (!isCurrent(acquisitionId)) return
        lossHandled = true
        val callback = onPauseCallback
        onLostCallback = null
        onPauseCallback = null
        try {
            // Notify before dropping route/device state so callers can remember the route.
            callback?.invoke()
        } finally {
            if (activeAcquisitionId == acquisitionId) {
                restoreResources(clearDevice = true)
                refreshRoutes()
            }
        }
    }

    private fun handleDevicesRemoved(
        acquisitionId: Long,
        removedDevices: Array<out AudioDeviceInfo>?,
    ) {
        if (!isCurrent(acquisitionId)) return
        val removed = removedDevices?.toList().orEmpty()
        val activeExternal = activeExternalDeviceId
        val activeRemoved = activeExternal != null && removed.any { it.id == activeExternal }
        val selectedId = _selected.value
        val lostExternal =
            (activeRemoved && (selectedId == null || selectedId == activeExternal)) ||
                (selectedId != null && selectedExternal && removed.any { it.id == selectedId })
        if (lostExternal) {
            handleLoss(acquisitionId)
            return
        }
        if (activeRemoved) activeExternalDeviceId = null
        refreshRoutes()
        scheduleRouteWake()
    }

    private fun handleCommunicationDeviceChanged(acquisitionId: Long) {
        if (!isCurrent(acquisitionId)) return
        val manager = audioManager ?: return
        val devices = availableCommunicationDevices(manager)
        val actual = currentRouteDevice(manager)
        val mode = runCatching { manager.mode }.getOrNull()
        val frameworkIdle = mode == AudioManager.MODE_NORMAL
        val preference = currentPreference()
        val availableRoutes = devices?.map { it.toAudioRoute() }
        val waiter = routeWaiter
        val switchTargetId = waiter?.switchTargetIdFor(preference)
        val fallback = onBluetoothFallback
        val explicitFallback = CallAudioRoutePolicy.explicitExternalFallback(preference, actual)
        var microphoneMuted = false
        if (explicitFallback != null) {
            microphoneMuted = runCatching { manager.isMicrophoneMute }.getOrDefault(true)
            if (microphoneMuted || (mode != null && isTelephonyOrCallMode(mode))) {
                handlePause(acquisitionId)
                return
            }
        }
        val targetIsBluetoothHeadset = preference?.id?.let { id ->
            devices?.any { it.id == id && isBluetoothHeadsetDeviceType(it.type) }
        } == true
        if (waiter == null && fallback != null && mode != null &&
            !isTelephonyOrCallMode(mode) && focusRequest != null && !microphoneMuted
        ) {
            val fallbackTarget = CallAudioRoutePolicy.bluetoothFallbackTarget(
                preference = preference,
                activeExternalId = activeExternalDeviceId,
                actual = actual,
                available = availableRoutes,
                targetIsBluetoothHeadset = targetIsBluetoothHeadset,
            )
            if (fallbackTarget != null) {
                val handled = fallback {
                    confirmBluetoothFallback(acquisitionId, fallbackTarget)
                }
                if (handled) return
            } else if (
                CallAudioRoutePolicy.missingAvailabilityFallbackTarget(
                    preference = preference,
                    actual = actual,
                    available = availableRoutes,
                ) != null
            ) {
                val handled = fallback {
                    throw VoiceFailure(ACTIVE_AUDIO_DEVICE_LOST_ERROR)
                }
                if (handled) return
            }
        }
        val decision = CallAudioRoutePolicy.externalRoute(
            preference = preference,
            previousExternalId = activeExternalDeviceId,
            actual = actual,
            frameworkIdle = frameworkIdle,
            available = availableRoutes,
            switchTargetId = switchTargetId,
        )
        if (decision == RouteAction.FailExternalLost) {
            handleLoss(acquisitionId)
            return
        }
        val transientSwitch = CallAudioRoutePolicy.transientSwitchFallback(
            preference = preference,
            switchTargetId = switchTargetId,
            actual = actual,
            available = availableRoutes,
        )
        activeExternalDeviceId = when {
            actual?.kind == AudioRouteKind.EXTERNAL -> actual.id
            transientSwitch -> activeExternalDeviceId
            else -> null
        }
        if (devices != null) applyRoutes(devices)
        scheduleRouteWake()
    }

    private fun restoreResources(clearDevice: Boolean) {
        cancelRouteWait()
        val manager = audioManager

        val callback = deviceCallback
        deviceCallback = null
        if (manager != null && callback != null) {
            runCatching { manager.unregisterAudioDeviceCallback(callback) }
        }

        val listener = communicationDeviceListener
        communicationDeviceListener = null
        if (manager != null && listener != null) {
            runCatching { manager.removeOnCommunicationDeviceChangedListener(listener) }
        }

        val modeListener = modeChangedListener
        modeChangedListener = null
        if (manager != null && modeListener != null) {
            runCatching { manager.removeOnModeChangedListener(modeListener) }
        }

        val muteReceiver = microphoneMuteReceiver
        microphoneMuteReceiver = null
        if (muteReceiver != null) {
            runCatching { appContext.unregisterReceiver(muteReceiver) }
        }

        val request = focusRequest
        focusRequest = null
        if (manager != null && request != null) {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }

        if (manager != null && clearDevice) {
            clearRouteDevice(manager)
        }

        if (modeOwned) {
            modeOwned = false
            if (manager != null) {
                // Release the owned mode request even if the platform already dropped the
                // global mode to MODE_NORMAL; otherwise an inactive entry can remain.
                try {
                    manager.mode = AudioManager.MODE_NORMAL
                } catch (_: Exception) {
                }
            }
        }

        activeAcquisitionId = 0L
        acquired = false
        activeExternalDeviceId = null
        _selected.value = null
        selectedExternal = false
        defaultRouteResetPending = false
        onLostCallback = null
        onPauseCallback = null
    }

    private fun isTelephonyOrCallMode(mode: Int): Boolean = when (mode) {
        AudioManager.MODE_IN_CALL,
        AudioManager.MODE_RINGTONE,
        AudioManager.MODE_CALL_SCREENING,
        AudioManager.MODE_CALL_REDIRECT,
        AudioManager.MODE_COMMUNICATION_REDIRECT -> true
        else -> false
    }

    private fun currentCommunicationDevice(manager: AudioManager): AudioDeviceInfo? = try {
        manager.communicationDevice
    } catch (e: Exception) {
        null
    }

    private fun currentRouteDevice(manager: AudioManager?): AudioRoute? {
        if (manager == null) return null
        return currentCommunicationDevice(manager)?.toAudioRoute()
    }

    private fun AudioDeviceInfo.toAudioRoute(): AudioRoute =
        AudioRoute(id, if (isExternalDeviceType(type)) AudioRouteKind.EXTERNAL else AudioRouteKind.BUILT_IN)

    private fun currentPreference(): AudioRoute? {
        val id = _selected.value ?: return null
        return AudioRoute(
            id = id,
            kind = if (selectedExternal) AudioRouteKind.EXTERNAL else AudioRouteKind.BUILT_IN,
        )
    }

    private fun trackActualExternal(actual: AudioRoute?) {
        activeExternalDeviceId = actual?.takeIf { it.kind == AudioRouteKind.EXTERNAL }?.id
    }

    private fun availableCommunicationDevices(manager: AudioManager): List<AudioDeviceInfo>? = try {
        manager.getAvailableCommunicationDevices()
    } catch (e: Exception) {
        null
    }

    private fun clearRouteDevice(manager: AudioManager): Boolean =
        runCatching { manager.clearCommunicationDevice() }.isSuccess

    private fun currentExternalDeviceId(manager: AudioManager): Int? =
        currentRouteDevice(manager)?.takeIf { it.kind == AudioRouteKind.EXTERNAL }?.id

    private fun isCommunicationDeviceAvailable(manager: AudioManager, id: Int): Boolean =
        availableCommunicationDevices(manager)?.any { it.id == id } ?: false

    private fun isCurrent(acquisitionId: Long): Boolean =
        acquired && !lossHandled && activeAcquisitionId == acquisitionId

    private fun scheduleRouteWake() {
        val waiter = routeWaiter ?: return
        mainHandler.post { waiter.wake() }
    }

    private fun cancelRouteWait() {
        val waiter = routeWaiter ?: return
        routeWaiter = null
        waiter.cancel(wakeNow = false)
        mainHandler.post { waiter.wake() }
    }

    private fun refreshRoutes() {
        val manager = audioManager
        if (manager == null) {
            _routes.value = emptyList()
            return
        }
        val devices = availableCommunicationDevices(manager) ?: return
        applyRoutes(devices)
    }

    private fun applyRoutes(devices: List<AudioDeviceInfo>) {
        val unique = LinkedHashMap<Int, AudioDeviceInfo>()
        for (device in devices) {
            if (!unique.containsKey(device.id)) {
                unique[device.id] = device
            }
        }
        val sorted = unique.values.sortedWith(
            compareBy<AudioDeviceInfo> { typeOrder(it.type) }.thenBy { it.id }
        )
        val typeCounts = sorted.groupingBy { it.type }.eachCount()
        val seenByType = HashMap<Int, Int>()
        val routes = sorted.map { device ->
            val occurrence = (seenByType[device.type] ?: 0) + 1
            seenByType[device.type] = occurrence
            val baseLabel = labelForType(device.type)
            val label = if ((typeCounts[device.type] ?: 0) > 1) {
                "$baseLabel $occurrence"
            } else {
                baseLabel
            }
            Route(device.id, label)
        }
        _routes.value = routes

        when (CallAudioRoutePolicy.selectionRoute(
            currentPreference(),
            devices.map { it.toAudioRoute() },
        )) {
            RouteAction.ClearBuiltIn -> {
                _selected.value = null
                selectedExternal = false
                defaultRouteResetPending = true
            }
            RouteAction.FailExternalLost -> {
                if (isCurrent(activeAcquisitionId)) {
                    handleLoss(activeAcquisitionId)
                    return
                }
            }
            else -> Unit
        }
    }

    private fun typeOrder(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 0
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> 1
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 2
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> 3
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> 4
        else -> 5
    }

    private fun labelForType(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        AudioDeviceInfo.TYPE_TELEPHONY -> "Phone"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "Speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth audio"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE speaker"
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB audio"
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI audio"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
        else -> "Audio device"
    }

    private fun isBluetoothHeadsetDeviceType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET -> true
        else -> false
    }

    private fun isExternalDeviceType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_UNKNOWN -> false
        else -> true
    }

    companion object {
        private const val MICROPHONE_MUTED_MESSAGE =
            "The microphone is muted by the system. Unmute it and try again."
    }
}
