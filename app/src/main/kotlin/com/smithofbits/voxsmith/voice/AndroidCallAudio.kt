package com.smithofbits.voxsmith.voice

import android.content.Context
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

    private var nextAcquisitionId = 0L
    private var activeAcquisitionId = 0L
    private var acquired = false
    private var lossHandled = false
    private var onLostCallback: (() -> Unit)? = null
    private var modeOwned = false
    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var communicationDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var activeExternalDeviceId: Int? = null

    private val communicationAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        refreshRoutes()
    }

    override fun acquire(onLost: () -> Unit) {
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

        val acquisitionId = ++nextAcquisitionId
        activeAcquisitionId = acquisitionId
        lossHandled = false
        onLostCallback = onLost

        val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            if (focusChange != AudioManager.AUDIOFOCUS_GAIN) {
                handleLoss(acquisitionId)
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
            activeExternalDeviceId = null

            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (!isCurrent(acquisitionId)) return
                    refreshRoutes()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    handleDevicesRemoved(acquisitionId, removedDevices)
                }
            }
            deviceCallback = callback
            manager.registerAudioDeviceCallback(callback, mainHandler)

            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                handleCommunicationDeviceChanged(acquisitionId, device)
            }
            communicationDeviceListener = listener
            manager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)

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
        val previousExternal = activeExternalDeviceId

        if (id == null) {
            _selected.value = null
            try {
                manager.clearCommunicationDevice()
            } catch (e: Exception) {
                _selected.value = previousSelected
                activeExternalDeviceId = previousExternal
                return false
            }
            // Returning to the default route can still leave an external route active;
            // keep tracking it so a later disconnect still triggers onLost.
            val current = currentCommunicationDevice(manager)
            activeExternalDeviceId = when {
                current != null ->
                    current.id.takeIf { isExternalDeviceType(current.type) }
                previousExternal != null &&
                    isCommunicationDeviceAvailable(manager, previousExternal) -> previousExternal
                else -> null
            }
            refreshRoutes()
            return true
        }

        val device = try {
            manager.getAvailableCommunicationDevices().firstOrNull { it.id == id }
        } catch (e: Exception) {
            null
        } ?: return false

        _selected.value = id
        activeExternalDeviceId = if (isExternalDeviceType(device.type)) id else null
        val accepted = try {
            manager.setCommunicationDevice(device)
        } catch (e: Exception) {
            false
        }
        if (!accepted) {
            _selected.value = previousSelected
            activeExternalDeviceId = previousExternal
            return false
        }
        return true
    }

    override fun release() {
        releaseInternal()
    }

    private fun releaseInternal() {
        val hadResources = acquired || focusRequest != null || deviceCallback != null ||
            communicationDeviceListener != null || modeOwned
        // Invalidate queued callbacks before touching shared audio state.
        activeAcquisitionId = 0L
        lossHandled = true
        if (!hadResources) {
            _selected.value = null
            activeExternalDeviceId = null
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

    private fun handleDevicesRemoved(
        acquisitionId: Long,
        removedDevices: Array<out AudioDeviceInfo>?,
    ) {
        if (!isCurrent(acquisitionId)) return
        val removed = removedDevices?.toList().orEmpty()
        val activeExternal = activeExternalDeviceId
        val selectedId = _selected.value
        val lostExternal =
            (activeExternal != null && removed.any { it.id == activeExternal }) ||
                (selectedId != null && removed.any {
                    it.id == selectedId && isExternalDeviceType(it.type)
                })
        if (lostExternal) {
            handleLoss(acquisitionId)
            return
        }
        if (selectedId != null && removed.any { it.id == selectedId }) {
            _selected.value = null
        }
        refreshRoutes()
    }

    private fun handleCommunicationDeviceChanged(
        acquisitionId: Long,
        device: AudioDeviceInfo?,
    ) {
        if (!isCurrent(acquisitionId)) return
        val manager = audioManager
        val previousExternal = activeExternalDeviceId
        val newExternal = if (device != null && isExternalDeviceType(device.type)) {
            device.id
        } else {
            null
        }
        if (previousExternal != null && newExternal != previousExternal) {
            val previousStillAvailable = manager != null && isCommunicationDeviceAvailable(
                manager,
                previousExternal
            )
            if (newExternal == null || !previousStillAvailable) {
                activeExternalDeviceId = newExternal
                handleLoss(acquisitionId)
                return
            }
        }
        refreshRoutes()
        val selectedId = _selected.value
        if (selectedId != null && device?.id != selectedId) {
            _selected.value = null
        }
        activeExternalDeviceId = newExternal
    }

    private fun restoreResources(clearDevice: Boolean) {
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

        val request = focusRequest
        focusRequest = null
        if (manager != null && request != null) {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }

        if (manager != null && clearDevice) {
            runCatching { manager.clearCommunicationDevice() }
        }

        if (modeOwned) {
            modeOwned = false
            if (manager != null) {
                try {
                    if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        manager.mode = AudioManager.MODE_NORMAL
                    }
                } catch (_: Exception) {
                }
            }
        }

        activeAcquisitionId = 0L
        acquired = false
        activeExternalDeviceId = null
        _selected.value = null
        onLostCallback = null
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

    private fun currentExternalDeviceId(manager: AudioManager): Int? =
        currentCommunicationDevice(manager)
            ?.takeIf { isExternalDeviceType(it.type) }
            ?.id

    private fun isCommunicationDeviceAvailable(manager: AudioManager, id: Int): Boolean = try {
        manager.getAvailableCommunicationDevices().any { it.id == id }
    } catch (e: Exception) {
        false
    }

    private fun isCurrent(acquisitionId: Long): Boolean =
        acquired && !lossHandled && activeAcquisitionId == acquisitionId

    private fun refreshRoutes() {
        val manager = audioManager
        if (manager == null) {
            _routes.value = emptyList()
            return
        }
        val devices = try {
            manager.getAvailableCommunicationDevices()
        } catch (e: Exception) {
            emptyList()
        }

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

        val selectedId = _selected.value
        if (selectedId != null && routes.none { it.id == selectedId }) {
            _selected.value = null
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

    private fun isExternalDeviceType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_UNKNOWN -> false
        else -> true
    }
}
