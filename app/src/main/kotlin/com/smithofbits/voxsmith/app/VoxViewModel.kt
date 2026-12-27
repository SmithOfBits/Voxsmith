package com.smithofbits.voxsmith.app

import android.app.Application
import android.app.KeyguardManager
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Conversation
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.network.OpenCodeClient
import com.smithofbits.voxsmith.network.Session
import com.smithofbits.voxsmith.network.SessionPage
import com.smithofbits.voxsmith.speech.prepareSpeech
import com.smithofbits.voxsmith.voice.AndroidCallAudio
import com.smithofbits.voxsmith.voice.AndroidVoiceInput
import com.smithofbits.voxsmith.voice.AndroidVoiceOutput
import com.smithofbits.voxsmith.voice.MicrophoneAccess
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val SAVED_PASSWORD_MESSAGE = "Saved password couldn't be used. Enter it again."
private const val BACKGROUND_NOTIFICATIONS_ISSUE =
    "Background calls need notification controls. Allow notifications for Voxsmith in Android settings, or start this call in the foreground only."
private const val BACKGROUND_SERVICE_FAILED_MESSAGE =
    "Couldn't start the background call service. Try again."
private const val BACKGROUND_PENDING_TIMEOUT_MESSAGE =
    "Background call didn't start in time. Try again."
private const val BACKGROUND_STOPPED_MESSAGE = "Background call stopped. Start a new call."
private const val BACKGROUND_NOT_VISIBLE_MESSAGE = "Background call couldn't start because Voxsmith isn't visible."
private const val BACKGROUND_CONNECTION_CHANGED_MESSAGE =
    "The connection changed before the call could start. Start it again."
private const val BACKGROUND_SESSION_CHANGED_MESSAGE =
    "The selected session changed before the call could start. Start it again."
private const val START_NOT_VISIBLE_MESSAGE = "Start calls from the visible Voxsmith screen."
private const val DEVICE_LOCKED_MESSAGE = "Unlock the device before starting a call."
private const val MICROPHONE_MUTED_MESSAGE =
    "The microphone is muted by the system. Unmute it and try again."
private const val RESUME_NOTIFICATIONS_MESSAGE =
    "Notifications are unavailable. Allow notifications for Voxsmith and try again."
private const val UNMUTE_NOTIFICATIONS_MESSAGE =
    "Notification controls are unavailable. Allow notifications for Voxsmith and try again."
private const val BACKGROUND_PENDING_TIMEOUT_MS = 5_000L

private sealed class CommitOutcome {
    class Committed(val sameTarget: Boolean, val selected: Session?) : CommitOutcome()
    object Stale : CommitOutcome()
    class Failed(val message: String) : CommitOutcome()
}

private class PendingBackground(
    val token: String,
    val client: OpenCodeClient,
    val session: Session,
    val language: String,
    val rate: Float,
    val hasMic: Boolean,
    val streaming: Boolean,
    val naturalInterruption: Boolean,
    val automaticMicrophoneMute: Boolean,
    val callSoundEffects: Boolean,
)

/**
 * App state glue for the Compose UI. Every public action is expected on the main thread; disk
 * and network work is moved to [Dispatchers.IO], and only the latest operation may commit state.
 */
class VoxViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext ?: application
    private val cipher: SecretCipher = AndroidKeystoreCipher()
    private val storage = AppConfigStorage(appContext, cipher)
    private val audio = AndroidCallAudio(appContext)
    private val voiceInput = AndroidVoiceInput(appContext)
    private val voiceOutput = AndroidVoiceOutput(
        appContext,
        beforePlayback = audio::beforePlayback,
        selectedDeviceId = { audio.selected.value },
    )

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _backgroundToken = MutableStateFlow<String?>(null)
    val backgroundToken: StateFlow<String?> = _backgroundToken.asStateFlow()

    private val _backgroundIssue = MutableStateFlow<String?>(null)
    val backgroundIssue: StateFlow<String?> = _backgroundIssue.asStateFlow()

    val routes: StateFlow<List<Route>> = audio.routes
    val selectedRoute: StateFlow<Int?> = audio.selected

    private val conversationRef = MutableStateFlow<Conversation?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val call: StateFlow<CallState> = conversationRef
        .flatMapLatest { conversation -> conversation?.state ?: flowOf(CallState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, CallState())

    private val configMutex = Mutex()
    private var epoch = 0L
    private var sessionsOp = 0L

    // All of these are confined to the main thread (including configMutex blocks on main).
    private var persistedConfig: StoredConfig? = null
    private var remote: OpenCodeClient? = null
    private var conversation: Conversation? = null
    private var conversationRemote: OpenCodeClient? = null
    private var callScope: CoroutineScope? = null
    private var pageCursor: String? = null

    private var connectJob: Job? = null
    private var sessionsJob: Job? = null
    private val initLoadJob: Job

    // Background call ownership is main-confined. The token is nonnull only while a pending or
    // active background call owns the shared store; stale tokens never affect a new generation.
    private val backgroundTokens = BackgroundCallPolicy()
    private var pendingBackground: PendingBackground? = null
    private var backgroundConversation: Conversation? = null
    private var pendingBackgroundJob: Job? = null
    private var backgroundStateJob: Job? = null
    private var hostVisible = false

    init {
        audio.onBluetoothFallback = voiceOutput::recoverBluetoothPlayback
        initLoadJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) { storage.load() }
            when (loaded) {
                is ConfigLoad.Missing -> Unit
                is ConfigLoad.Corrupt -> {
                    if (epoch == 0L) {
                        _state.update { it.copy(error = "Saved settings couldn't be read.") }
                    }
                }
                is ConfigLoad.Loaded -> {
                    val config = loaded.config
                    persistedConfig = config
                    _state.update { current ->
                        current.copy(
                            origin = config.origin,
                            username = config.username,
                            language = config.language,
                            rate = config.rate,
                            streaming = config.streaming,
                            naturalInterruption = config.naturalInterruption,
                            backgroundConversations = config.backgroundConversations,
                            automaticMicrophoneMute = config.automaticMicrophoneMute,
                            callSoundEffects = config.callSoundEffects,
                            saved = true,
                            selected = config.selected?.toSession(),
                        )
                    }
                    if (epoch == 0L) launchAutoRestore(config)
                }
            }
        }
    }

    fun connect(origin: String, username: String, secret: String, pair: Boolean) {
        val request = when (val parsed = ConnectionRules.parse(origin, username, pair)) {
            is ConnectionRequest.Invalid -> {
                _state.update { it.copy(error = parsed.message) }
                return
            }
            is ConnectionRequest.Valid -> parsed
        }
        ConnectionRules.secretError(secret, pair)?.let { message ->
            _state.update { it.copy(error = message) }
            return
        }

        connectJob?.cancel()
        sessionsJob?.cancel()
        val myEpoch = ++epoch
        sessionsOp++
        _state.update { it.copy(busy = true, error = null) }

        connectJob = viewModelScope.launch {
            try {
                initLoadJob.join()
                if (!isCurrent(myEpoch)) return@launch

                val stored = persistedConfig
                val secretBlank = secret.isBlank()
                val canReuse = ConnectionRules.canReuseStoredSecret(
                    storedOrigin = stored?.origin,
                    storedUsername = stored?.username,
                    hasStoredCredential = stored?.credential?.isNotEmpty() == true,
                    origin = request.origin,
                    username = request.username,
                    secretBlank = secretBlank,
                    pair = request.pair,
                )
                if (secretBlank && !canReuse) {
                    failConnect(
                        myEpoch,
                        if (pair) "Enter the one-time pairing code." else "Enter the password."
                    )
                    return@launch
                }

                if (canReuse && stored != null) {
                    val credential = try {
                        withContext(Dispatchers.IO) {
                            cipher.decrypt(
                                stored.credential,
                                CredentialBinding.aad(request.origin, request.username)
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (!isCurrent(myEpoch)) return@launch
                    if (credential.isNullOrEmpty()) {
                        _state.update { current ->
                            current.copy(
                                busy = false,
                                saved = if (remote == null) false else current.saved,
                                error = SAVED_PASSWORD_MESSAGE,
                            )
                        }
                        return@launch
                    }
                    connectWithCredential(
                        myEpoch = myEpoch,
                        origin = request.origin,
                        username = request.username,
                        credential = credential,
                        newCredential = false,
                        persistPrefs = true,
                    )
                    return@launch
                }

                val credential: String = if (pair) {
                    val paired = try {
                        withContext(Dispatchers.IO) { OpenCodeClient.pair(request.origin, secret) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failConnect(myEpoch, safeErrorMessage(e, "Pairing failed."))
                        return@launch
                    }
                    if (!isCurrent(myEpoch)) return@launch
                    if (paired.isBlank()) {
                        failConnect(myEpoch, "Pairing failed.")
                        return@launch
                    }
                    paired
                } else {
                    secret
                }
                connectWithCredential(
                    myEpoch = myEpoch,
                    origin = request.origin,
                    username = request.username,
                    credential = credential,
                    newCredential = true,
                    persistPrefs = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failConnect(myEpoch, safeErrorMessage(e, "Could not connect to the server."))
            }
        }
    }

    private fun launchAutoRestore(config: StoredConfig) {
        val myEpoch = epoch
        if (myEpoch != 0L) return
        connectJob?.cancel()
        _state.update { it.copy(busy = true, error = null) }
        connectJob = viewModelScope.launch {
            try {
                val credential = withContext(Dispatchers.IO) {
                    cipher.decrypt(
                        config.credential,
                        CredentialBinding.aad(config.origin, config.username)
                    )
                }
                if (!isCurrent(myEpoch)) return@launch
                if (credential.isNullOrEmpty()) {
                    _state.update {
                        it.copy(saved = false, busy = false, error = SAVED_PASSWORD_MESSAGE)
                    }
                    return@launch
                }
                connectWithCredential(
                    myEpoch = myEpoch,
                    origin = config.origin,
                    username = config.username,
                    credential = credential,
                    newCredential = false,
                    persistPrefs = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failConnect(myEpoch, safeErrorMessage(e, "Could not reconnect to the server."))
            }
        }
    }

    private suspend fun connectWithCredential(
        myEpoch: Long,
        origin: String,
        username: String,
        credential: String,
        newCredential: Boolean,
        persistPrefs: Boolean,
    ) {
        val client = try {
            withContext(Dispatchers.IO) { OpenCodeClient(origin, username, credential) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failConnect(myEpoch, safeErrorMessage(e, "Could not connect to the server."))
            return
        }
        if (!isCurrent(myEpoch)) return

        val version = try {
            withContext(Dispatchers.IO) { client.test() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failConnect(myEpoch, safeErrorMessage(e, "Authentication failed."))
            return
        }
        if (!isCurrent(myEpoch)) return

        var outcome: CommitOutcome = CommitOutcome.Failed("Couldn't save settings.")
        try {
            configMutex.withLock {
                if (!isCurrent(myEpoch)) {
                    outcome = CommitOutcome.Stale
                    return@withLock
                }
                val base = persistedConfig
                val sameTarget = ConnectionRules.isSameTarget(
                    base?.origin, base?.username, origin, username
                )
                val current = _state.value
                val restoredSelection = if (sameTarget) {
                    current.selected ?: base?.selected?.toSession()
                } else {
                    null
                }
                val blob: ByteArray
                if (newCredential) {
                    val encrypted = withContext(Dispatchers.IO) {
                        cipher.encrypt(credential, CredentialBinding.aad(origin, username))
                    }
                    if (encrypted == null) {
                        outcome = CommitOutcome.Failed("Couldn't protect the password.")
                        return@withLock
                    }
                    blob = encrypted
                } else {
                    val existing = base?.credential
                    if (existing == null || existing.isEmpty() || !sameTarget) {
                        outcome = CommitOutcome.Failed(SAVED_PASSWORD_MESSAGE)
                        return@withLock
                    }
                    blob = existing
                }

                if (newCredential) {
                    val config = StoredConfig(
                        origin = origin,
                        username = username,
                        language = current.language,
                        rate = current.rate,
                        streaming = current.streaming,
                        naturalInterruption = current.naturalInterruption,
                        backgroundConversations = current.backgroundConversations,
                        automaticMicrophoneMute = current.automaticMicrophoneMute,
                        callSoundEffects = current.callSoundEffects,
                        selected = restoredSelection?.toStoredSelection(),
                        credential = blob,
                    )
                    val written = withContext(Dispatchers.IO) { storage.write(config) }
                    if (!written) {
                        outcome = CommitOutcome.Failed("Couldn't save settings.")
                        return@withLock
                    }
                    if (!isCurrent(myEpoch)) {
                        outcome = CommitOutcome.Stale
                        return@withLock
                    }
                    persistedConfig = config
                }
                outcome = CommitOutcome.Committed(sameTarget, restoredSelection)
            }
        } catch (e: CancellationException) {
            // A cancelled attempt may have finished a file write; restore the committed snapshot.
            repairStorage()
            throw e
        } catch (_: Exception) {
            outcome = CommitOutcome.Failed("Couldn't save settings.")
        }

        when (val result = outcome) {
            is CommitOutcome.Stale -> {
                repairStorage()
                return
            }
            is CommitOutcome.Failed -> {
                failConnect(myEpoch, result.message)
                return
            }
            is CommitOutcome.Committed -> {
                if (!isCurrent(myEpoch)) {
                    repairStorage()
                    return
                }
                val keepSessions = result.sameTarget
                cancelBackgroundForReset()
                disposeConversation()
                remote = client
                if (!keepSessions) pageCursor = null
                _state.update { current ->
                    current.copy(
                        origin = origin,
                        username = username,
                        saved = true,
                        version = version,
                        busy = true,
                        error = null,
                        sessions = if (keepSessions) current.sessions else emptyList(),
                        more = if (keepSessions) current.more else false,
                        selected = if (keepSessions) result.selected else null,
                    )
                }
                if (!newCredential && persistPrefs) {
                    schedulePreferencePersist()
                } else {
                    syncPreferencesIfNeeded()
                }
                fetchFirstPageAfterConnect(client, myEpoch)
            }
        }
    }

    fun refresh() {
        val client = remote
        if (client == null) {
            if (connectJob?.isActive != true) {
                _state.update { current ->
                    if (current.busy) current else current.copy(error = "Reconnect to the server first.")
                }
            }
            return
        }
        if (connectJob?.isActive == true) return

        sessionsJob?.cancel()
        val myEpoch = epoch
        val myOp = ++sessionsOp
        _state.update { it.copy(busy = true, error = null) }
        sessionsJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) { client.sessions(null) }
                if (!isSessionsCurrent(myEpoch, myOp, client)) return@launch
                applyFirstPage(page)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isSessionsCurrent(myEpoch, myOp, client)) {
                    _state.update {
                        it.copy(
                            busy = false,
                            error = safeErrorMessage(e, "Couldn't load sessions."),
                        )
                    }
                }
            }
        }
    }

    fun loadMore() {
        val client = remote ?: return
        if (_state.value.busy || !_state.value.more) return
        val cursor = pageCursor?.takeIf { it.isNotBlank() } ?: return

        val myEpoch = epoch
        val myOp = ++sessionsOp
        _state.update { it.copy(busy = true, error = null) }
        sessionsJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) { client.sessions(cursor) }
                if (!isSessionsCurrent(myEpoch, myOp, client)) return@launch
                val merged = SessionPaging.merge(_state.value.sessions, page.items) { it.id }
                val next = SessionPaging.nextCursor(page.next, cursor)
                pageCursor = next
                _state.update { current ->
                    val selected = SessionPaging.resolveSelection(
                        merged, current.selected ?: persistedConfig?.selected?.toSession(), null
                    ) { it.id }
                    current.copy(
                        sessions = merged,
                        more = next != null,
                        selected = selected,
                        busy = false,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isSessionsCurrent(myEpoch, myOp, client)) {
                    _state.update {
                        it.copy(
                            busy = false,
                            error = safeErrorMessage(e, "Couldn't load more sessions."),
                        )
                    }
                }
            }
        }
    }

    fun select(session: Session) {
        if (isCallActive()) {
            if (_state.value.selected?.id == session.id) return
            _state.update { it.copy(error = "End the call before changing sessions.") }
            return
        }
        _state.update { it.copy(selected = session, error = null) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun speech(language: String, rate: Float) {
        SpeechRules.languageError(language)?.let { message ->
            _state.update { it.copy(error = message) }
            return
        }
        SpeechRules.rateError(rate)?.let { message ->
            _state.update { it.copy(error = message) }
            return
        }
        val normalized = SpeechRules.normalizeLanguage(language)
        _state.update { it.copy(language = normalized, rate = rate) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun streaming(enabled: Boolean) {
        if (_state.value.streaming == enabled) return
        _state.update { it.copy(streaming = enabled) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun naturalInterruption(enabled: Boolean) {
        if (_state.value.naturalInterruption == enabled) return
        _state.update { it.copy(naturalInterruption = enabled) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun backgroundConversations(enabled: Boolean) {
        if (_state.value.backgroundConversations == enabled) return
        if (isCallBusy()) {
            _state.update { it.copy(error = "End the call before changing background calls.") }
            return
        }
        _backgroundIssue.value = null
        _state.update { it.copy(backgroundConversations = enabled) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun automaticMicrophoneMute(enabled: Boolean) {
        if (_state.value.automaticMicrophoneMute == enabled) return
        _state.update { it.copy(automaticMicrophoneMute = enabled) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun callSoundEffects(enabled: Boolean) {
        if (_state.value.callSoundEffects == enabled) return
        _state.update { it.copy(callSoundEffects = enabled) }
        if (_state.value.saved) schedulePreferencePersist()
    }

    fun dismissBackgroundIssue() {
        _backgroundIssue.value = null
    }

    fun forget() {
        connectJob?.cancel()
        sessionsJob?.cancel()
        initLoadJob.cancel()
        epoch++
        sessionsOp++
        persistedConfig = null
        pageCursor = null
        remote = null
        cancelBackgroundForReset()
        disposeConversation()
        _backgroundIssue.value = null
        _state.value = AppState()
        viewModelScope.launch {
            configMutex.withLock {
                if (persistedConfig != null) return@withLock
                val (filesCleared, keyCleared) = withContext(Dispatchers.IO) {
                    val files = storage.delete()
                    val key = cipher.deleteKey()
                    files to key
                }
                if (!filesCleared || !keyCleared) {
                    _state.update {
                        it.copy(
                            error = "Some saved data couldn't be removed. Clear Voxsmith app storage in system settings."
                        )
                    }
                }
            }
        }
    }

    fun start(hasMic: Boolean, foregroundOnly: Boolean = false) {
        val client = remote
        val snapshot = _state.value
        if (client == null) {
            _state.update { it.copy(error = "Reconnect to the server first.") }
            return
        }
        val session = snapshot.selected
        if (session == null) {
            _state.update { it.copy(error = "Select a session first.") }
            return
        }
        if (isCallActive()) return
        _backgroundIssue.value = null
        if (!hostVisible) {
            _state.update { it.copy(error = START_NOT_VISIBLE_MESSAGE) }
            return
        }
        if (!isDeviceInteractiveUnlocked()) {
            _state.update { it.copy(error = DEVICE_LOCKED_MESSAGE) }
            return
        }
        val wantsBackground = snapshot.backgroundConversations && !foregroundOnly
        if (wantsBackground) {
            if (!microphoneReady(hasMic)) {
                _state.update { it.copy(error = microphoneIssue(hasMic)) }
                return
            }
            if (!notificationsAvailable(create = true)) {
                _backgroundIssue.value = BACKGROUND_NOTIFICATIONS_ISSUE
                return
            }
            reserveBackgroundCall(client, session, snapshot, hasMic)
            return
        }
        if (!hasMic) {
            // Preserve the existing foreground error state for a denied microphone permission.
            startConversation(
                client = client,
                sessionId = session.id,
                language = snapshot.language,
                rate = snapshot.rate,
                hasMic = false,
                streaming = snapshot.streaming,
                naturalInterruption = snapshot.naturalInterruption,
                automaticMicrophoneMute = snapshot.automaticMicrophoneMute,
                callSoundEffects = snapshot.callSoundEffects,
            )
            return
        }
        if (!microphoneReady(hasMic)) {
            _state.update { it.copy(error = microphoneIssue(hasMic)) }
            return
        }
        startConversation(
            client = client,
            sessionId = session.id,
            language = snapshot.language,
            rate = snapshot.rate,
            hasMic = hasMic,
            streaming = snapshot.streaming,
            naturalInterruption = snapshot.naturalInterruption,
            automaticMicrophoneMute = snapshot.automaticMicrophoneMute,
            callSoundEffects = snapshot.callSoundEffects,
        )
    }

    fun resumeAudio() {
        if (!hostVisible) return
        if (!isDeviceInteractiveUnlocked()) return
        val conversation = conversation ?: return
        val snapshot = conversation.state.value
        if (!snapshot.active || !snapshot.audioPaused) return
        if (!microphoneUsable()) {
            _state.update { it.copy(error = microphoneIssue(hasMic = true)) }
            return
        }
        val activeToken = backgroundTokens.activeTokenOrNull
        if (activeToken != null && !serviceNotificationsReady(activeToken)) {
            _state.update { it.copy(error = RESUME_NOTIFICATIONS_MESSAGE) }
            return
        }
        try {
            conversation.resumeAudio()
            if (_state.value.error != null) _state.update { it.copy(error = null) }
        } catch (e: Exception) {
            _state.update { it.copy(error = safeErrorMessage(e, "Couldn't resume audio.")) }
        }
    }

    fun end() {
        val token = backgroundTokens.token
        if (token != null) {
            if (backgroundTokens.matchesPending(token)) {
                cancelPendingBackground(token)
            } else {
                endBackgroundCall(token)
            }
            return
        }
        val conversation = conversation ?: return
        try {
            conversation.end()
        } catch (e: Exception) {
            _state.update { it.copy(error = safeErrorMessage(e, "Couldn't end the call.")) }
        }
    }

    fun toggleMute() {
        val conversation = conversation ?: return
        val snapshot = conversation.state.value
        if (!snapshot.active) return
        if (snapshot.muted) {
            if (!hostVisible || !isDeviceInteractiveUnlocked()) return
            val issue = unmuteIssue()
            if (issue != null) {
                _state.update { it.copy(error = issue) }
                return
            }
        }
        try {
            conversation.toggleMute()
        } catch (e: Exception) {
            _state.update { it.copy(error = safeErrorMessage(e, "Couldn't change mute.")) }
        }
    }

    fun stopSpeaking() {
        val conversation = conversation ?: return
        try {
            conversation.stopSpeaking()
        } catch (e: Exception) {
            _state.update { it.copy(error = safeErrorMessage(e, "Couldn't stop speech.")) }
        }
    }

    fun reply(request: Request, answer: String) {
        val conversation = conversation ?: return
        try {
            conversation.reply(request, answer)
        } catch (e: Exception) {
            _state.update { it.copy(error = safeErrorMessage(e, "Couldn't send the reply.")) }
        }
    }

    fun route(id: Int?) {
        try {
            if (audio.select(id)) {
                if (_state.value.error != null) _state.update { it.copy(error = null) }
            } else {
                _state.update {
                    it.copy(
                        error = "Audio route couldn't be changed. Start the call and choose an available route."
                    )
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    error = safeErrorMessage(
                        e,
                        "Audio route couldn't be changed. Start the call and choose an available route."
                    )
                )
            }
        }
    }

    internal fun setHostVisible(visible: Boolean) {
        hostVisible = visible
    }

    internal fun onHostStopped() {
        val token = backgroundTokens.token
        if (token == null) {
            end()
            return
        }
        if (backgroundTokens.matchesPending(token)) {
            cancelPendingBackground(token)
        }
    }

    /**
     * Called by the foreground service only after promotion and notification controls are posted.
     * Returns false for stale/mismatched tokens; a second call for the active token is idempotent.
     */
    internal fun serviceReady(token: String): Boolean {
        if (backgroundTokens.matchesActive(token)) {
            val active = backgroundConversation ?: conversation
            if (active == null || !active.state.value.active) {
                finishBackgroundToken(token)
                return false
            }
            return true
        }
        if (!backgroundTokens.matchesPending(token)) return false
        val pending = pendingBackground?.takeIf { it.token == token }
        if (pending == null) {
            failPendingBackground(token, BACKGROUND_SERVICE_FAILED_MESSAGE, offerFallback = true)
            return false
        }
        val issue = pendingIssue(pending)
        if (issue != null) {
            failPendingBackground(
                token,
                issue,
                offerFallback = issue == BACKGROUND_NOTIFICATIONS_ISSUE,
            )
            return false
        }
        if (!backgroundTokens.promote(token)) return false
        pendingBackground = null
        cancelPendingBackgroundJob()
        val started = startConversation(
            client = pending.client,
            sessionId = pending.session.id,
            language = pending.language,
            rate = pending.rate,
            hasMic = pending.hasMic,
            streaming = pending.streaming,
            naturalInterruption = pending.naturalInterruption,
            automaticMicrophoneMute = pending.automaticMicrophoneMute,
            callSoundEffects = pending.callSoundEffects,
        )
        if (!started) {
            finishBackgroundToken(token)
            return false
        }
        val activeConversation = conversation
        if (activeConversation == null || !activeConversation.state.value.active) {
            finishBackgroundToken(token)
            return false
        }
        backgroundConversation = activeConversation
        observeBackgroundConversation(token, activeConversation)
        return true
    }

    internal fun serviceLost(token: String, message: String, offerFallback: Boolean = true) {
        if (!backgroundTokens.matches(token)) return
        val pending = backgroundTokens.matchesPending(token)
        val active = backgroundTokens.matchesActive(token)
        val feedback = message.trim().ifEmpty { BACKGROUND_STOPPED_MESSAGE }
        if (active) {
            val conversation = backgroundConversation ?: conversation
            if (conversation != null) {
                try {
                    conversation.end()
                } catch (_: Exception) {
                }
            }
        }
        _state.update { it.copy(error = feedback) }
        if (pending && offerFallback) {
            _backgroundIssue.value = feedback
        }
        finishBackgroundToken(token)
    }

    internal fun serviceLost(token: String, loss: CallServiceLoss) {
        val offerFallback = loss != CallServiceLoss.MICROPHONE &&
            loss != CallServiceLoss.NOTIFICATION_GONE
        serviceLost(token, CallServicePolicy.message(loss), offerFallback)
    }

    internal fun control(token: String, action: CallControl, generation: Long? = null) {
        if (!backgroundTokens.matches(token)) return
        if (action == CallControl.END) {
            endBackgroundCall(token)
            return
        }
        if (backgroundTokens.matchesPending(token)) {
            // The initial Connecting notification offers Mute; treat it as cancellation.
            if (action == CallControl.MUTE) cancelPendingBackground(token)
            return
        }
        val conversation = backgroundConversation ?: conversation
        if (conversation == null) {
            finishBackgroundToken(token)
            return
        }
        val snapshot = conversation.state.value
        if (!snapshot.active) {
            finishBackgroundToken(token)
            return
        }
        if (generation != null && snapshot.muteRevision != generation) return
        when (action) {
            CallControl.END -> Unit
            CallControl.MUTE -> {
                if (snapshot.muted) return
                try {
                    conversation.toggleMute()
                } catch (e: Exception) {
                    _state.update { it.copy(error = safeErrorMessage(e, "Couldn't change mute.")) }
                }
            }
            CallControl.UNMUTE -> {
                if (!snapshot.muted) return
                if (snapshot.audioPaused) return
                if (!canUnmuteInBackground(token, conversation)) return
                try {
                    conversation.toggleMute()
                } catch (e: Exception) {
                    _state.update { it.copy(error = safeErrorMessage(e, "Couldn't change mute.")) }
                }
            }
        }
    }

    override fun onCleared() {
        connectJob?.cancel()
        sessionsJob?.cancel()
        initLoadJob.cancel()
        cancelPendingBackgroundJob()
        val stateJob = backgroundStateJob
        backgroundStateJob = null
        stateJob?.cancel()
        pendingBackground = null
        backgroundConversation = null
        backgroundTokens.clear()
        _backgroundToken.value = null
        _backgroundIssue.value = null
        remote = null
        disposeConversation()
    }

    private suspend fun fetchFirstPageAfterConnect(client: OpenCodeClient, myEpoch: Long) {
        val myOp = ++sessionsOp
        try {
            val page = withContext(Dispatchers.IO) { client.sessions(null) }
            if (!isSessionsCurrent(myEpoch, myOp, client)) return
            applyFirstPage(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isSessionsCurrent(myEpoch, myOp, client)) {
                _state.update {
                    it.copy(
                        busy = false,
                        error = safeErrorMessage(e, "Couldn't load sessions."),
                    )
                }
            }
        }
    }

    private fun applyFirstPage(page: SessionPage) {
        val items = SessionPaging.dedupe(page.items) { it.id }
        val next = SessionPaging.nextCursor(page.next, null)
        pageCursor = next
        _state.update { current ->
            val selected = SessionPaging.resolveSelection(
                items,
                current.selected ?: persistedConfig?.selected?.toSession(),
                null,
            ) { it.id }
            current.copy(
                sessions = items,
                more = next != null,
                selected = selected,
                busy = false,
                error = null,
            )
        }
    }

    private fun isSessionsCurrent(myEpoch: Long, myOp: Long, client: OpenCodeClient): Boolean =
        epoch == myEpoch && sessionsOp == myOp && remote === client

    private fun schedulePreferencePersist() {
        viewModelScope.launch {
            var failed = false
            configMutex.withLock {
                val base = persistedConfig
                if (base == null) return@withLock
                val current = _state.value
                if (!current.saved) return@withLock
                val updated = StoredConfig(
                    origin = base.origin,
                    username = base.username,
                    language = current.language,
                    rate = current.rate,
                    streaming = current.streaming,
                    naturalInterruption = current.naturalInterruption,
                    backgroundConversations = current.backgroundConversations,
                    automaticMicrophoneMute = current.automaticMicrophoneMute,
                    callSoundEffects = current.callSoundEffects,
                    selected = current.selected?.toStoredSelection() ?: base.selected,
                    credential = base.credential,
                )
                val written = withContext(Dispatchers.IO) { storage.write(updated) }
                if (written) {
                    // Do not resurrect config after forget cleared it while disk I/O was running.
                    if (persistedConfig === base) persistedConfig = updated
                } else {
                    failed = true
                }
            }
            if (failed && persistedConfig != null) {
                _state.update { it.copy(error = "Couldn't save settings.") }
            }
        }
    }

    private fun syncPreferencesIfNeeded() {
        val stored = persistedConfig ?: return
        val current = _state.value
        val selected = current.selected?.toStoredSelection() ?: stored.selected
        if (stored.language != current.language || stored.rate != current.rate ||
            stored.streaming != current.streaming ||
            stored.naturalInterruption != current.naturalInterruption ||
            stored.backgroundConversations != current.backgroundConversations ||
            stored.automaticMicrophoneMute != current.automaticMicrophoneMute ||
            stored.callSoundEffects != current.callSoundEffects ||
            stored.selected != selected
        ) {
            schedulePreferencePersist()
        }
    }

    private fun repairStorage() {
        viewModelScope.launch {
            configMutex.withLock {
                val config = persistedConfig
                withContext(Dispatchers.IO) {
                    if (config == null) {
                        storage.delete()
                    } else {
                        storage.write(config)
                    }
                }
            }
        }
    }

    private fun ensureConversation(client: OpenCodeClient): Conversation {
        val existing = conversation
        if (existing != null && conversationRemote === client) return existing
        disposeConversation()
        val parentJob = viewModelScope.coroutineContext[Job]
        val scope = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(parentJob))
        val created = try {
            Conversation(scope, client, voiceInput, voiceOutput, audio) { text ->
                withContext(Dispatchers.Default) { prepareSpeech(text) }
            }
        } catch (e: Exception) {
            scope.cancel()
            throw e
        }
        conversation = created
        conversationRemote = client
        callScope = scope
        conversationRef.value = created
        return created
    }

    private fun disposeConversation() {
        val oldConversation = conversation
        val oldScope = callScope
        conversation = null
        conversationRemote = null
        callScope = null
        if (conversationRef.value != null) conversationRef.value = null
        if (oldConversation != null) runCatching { oldConversation.end() }
        oldScope?.cancel()
    }

    private fun startConversation(
        client: OpenCodeClient,
        sessionId: String,
        language: String,
        rate: Float,
        hasMic: Boolean,
        streaming: Boolean,
        naturalInterruption: Boolean,
        automaticMicrophoneMute: Boolean,
        callSoundEffects: Boolean,
    ): Boolean {
        return try {
            val conversation = ensureConversation(client)
            conversation.start(
                sessionId,
                language,
                rate,
                hasMic,
                streaming = streaming,
                naturalInterruption = naturalInterruption,
                automaticMicrophoneMute = automaticMicrophoneMute,
                callSoundEffects = callSoundEffects,
            )
            if (_state.value.error != null) {
                _state.update { it.copy(error = null) }
            }
            true
        } catch (e: Exception) {
            disposeConversation()
            _state.update { it.copy(error = safeErrorMessage(e, "Couldn't start the call.")) }
            false
        }
    }

    private fun reserveBackgroundCall(
        client: OpenCodeClient,
        session: Session,
        snapshot: AppState,
        hasMic: Boolean,
    ) {
        val token = UUID.randomUUID().toString()
        if (!backgroundTokens.reserve(token) || !VoxOwners.retainService(token)) {
            backgroundTokens.finish(token)
            _state.update { it.copy(error = BACKGROUND_SERVICE_FAILED_MESSAGE) }
            _backgroundIssue.value = BACKGROUND_SERVICE_FAILED_MESSAGE
            return
        }
        pendingBackground = PendingBackground(
            token = token,
            client = client,
            session = session,
            language = snapshot.language,
            rate = snapshot.rate,
            hasMic = hasMic,
            streaming = snapshot.streaming,
            naturalInterruption = snapshot.naturalInterruption,
            automaticMicrophoneMute = snapshot.automaticMicrophoneMute,
            callSoundEffects = snapshot.callSoundEffects,
        )
        _backgroundToken.value = token
        cancelPendingBackgroundJob()
        pendingBackgroundJob = viewModelScope.launch {
            delay(BACKGROUND_PENDING_TIMEOUT_MS)
            if (backgroundTokens.matchesPending(token)) {
                pendingBackgroundJob = null
                failPendingBackground(
                    token,
                    BACKGROUND_PENDING_TIMEOUT_MESSAGE,
                    offerFallback = true,
                )
            }
        }
        val started = runCatching { CallService.start(appContext, token) }.getOrDefault(false)
        if (!started) {
            failPendingBackground(token, BACKGROUND_SERVICE_FAILED_MESSAGE, offerFallback = true)
        }
    }

    private fun pendingIssue(pending: PendingBackground): String? {
        if (!hostVisible) return BACKGROUND_NOT_VISIBLE_MESSAGE
        if (!isDeviceInteractiveUnlocked()) return DEVICE_LOCKED_MESSAGE
        if (remote !== pending.client) return BACKGROUND_CONNECTION_CHANGED_MESSAGE
        if (_state.value.selected?.id != pending.session.id) return BACKGROUND_SESSION_CHANGED_MESSAGE
        if (!microphoneReady(pending.hasMic)) return microphoneIssue(pending.hasMic)
        if (!serviceNotificationsReady(pending.token)) return BACKGROUND_NOTIFICATIONS_ISSUE
        return null
    }

    private fun observeBackgroundConversation(token: String, observed: Conversation) {
        backgroundStateJob?.cancel()
        val job = viewModelScope.launch {
            observed.state.first { !it.active }
            if (backgroundTokens.matchesActive(token) && conversation === observed) {
                finishBackgroundToken(token)
            }
        }
        backgroundStateJob = job
    }

    private fun cancelPendingBackground(token: String) {
        if (!backgroundTokens.matchesPending(token)) return
        finishBackgroundToken(token)
    }

    private fun failPendingBackground(
        token: String,
        message: String,
        offerFallback: Boolean,
    ) {
        if (!backgroundTokens.matchesPending(token)) return
        _state.update { it.copy(error = message) }
        if (offerFallback) _backgroundIssue.value = message
        finishBackgroundToken(token)
    }

    private fun cancelPendingBackgroundJob() {
        val job = pendingBackgroundJob
        pendingBackgroundJob = null
        job?.cancel()
    }

    private fun finishBackgroundToken(token: String) {
        if (!backgroundTokens.matches(token)) return
        backgroundTokens.finish(token)
        if (pendingBackground?.token == token) pendingBackground = null
        backgroundConversation = null
        cancelPendingBackgroundJob()
        val stateJob = backgroundStateJob
        backgroundStateJob = null
        stateJob?.cancel()
        _backgroundToken.value = backgroundTokens.token
        VoxOwners.releaseService(token)
    }

    private fun endBackgroundCall(token: String) {
        if (!backgroundTokens.matches(token)) return
        if (backgroundTokens.matchesPending(token)) {
            cancelPendingBackground(token)
            return
        }
        val conversation = backgroundConversation ?: conversation
        if (conversation != null) {
            try {
                conversation.end()
            } catch (e: Exception) {
                _state.update { it.copy(error = safeErrorMessage(e, "Couldn't end the call.")) }
            }
        }
        finishBackgroundToken(token)
    }

    private fun cancelBackgroundForReset() {
        val token = backgroundTokens.token ?: return
        val conversation = if (backgroundTokens.matchesActive(token)) {
            backgroundConversation ?: conversation
        } else {
            null
        }
        if (conversation != null) {
            runCatching { conversation.end() }
        }
        finishBackgroundToken(token)
    }

    private fun unmuteIssue(): String? {
        if (!microphoneUsable()) return microphoneIssue(hasMic = true)
        val token = backgroundTokens.activeTokenOrNull ?: return null
        return if (serviceNotificationsReady(token)) null else UNMUTE_NOTIFICATIONS_MESSAGE
    }

    private fun canUnmuteInBackground(token: String, conversation: Conversation): Boolean {
        if (!backgroundTokens.matchesActive(token)) return false
        if (backgroundConversation !== conversation) return false
        if (!isDeviceInteractiveUnlocked()) return false
        if (!serviceNotificationsReady(token)) return false
        if (!microphoneUsable()) return false
        val snapshot = conversation.state.value
        return snapshot.active && !snapshot.audioPaused
    }

    private fun serviceNotificationsReady(token: String): Boolean =
        notificationsAvailable() && runCatching { CallNotification.posted(appContext, token) }.getOrDefault(false)

    private fun notificationsAvailable(create: Boolean = false): Boolean =
        runCatching { CallNotification.available(appContext, create = create) }.getOrDefault(false)

    private fun microphoneUsable(): Boolean =
        MicrophoneAccess.hasRecordAudioPermission(appContext) &&
            MicrophoneAccess.hasRecordAudioAppOp(appContext) &&
            !MicrophoneAccess.isMicrophoneGloballyMuted(appContext)

    private fun microphoneReady(hasMic: Boolean): Boolean =
        hasMic && microphoneUsable()

    private fun microphoneIssue(hasMic: Boolean): String = when {
        !hasMic || !MicrophoneAccess.hasRecordAudioPermission(appContext) ||
            !MicrophoneAccess.hasRecordAudioAppOp(appContext) ->
            Conversation.MICROPHONE_REQUIRED
        else -> MICROPHONE_MUTED_MESSAGE
    }

    private fun isDeviceInteractiveUnlocked(): Boolean {
        val power = runCatching { appContext.getSystemService(PowerManager::class.java) }.getOrNull()
            ?: return false
        if (!runCatching { power.isInteractive }.getOrDefault(false)) return false
        val keyguard = runCatching { appContext.getSystemService(KeyguardManager::class.java) }.getOrNull()
            ?: return false
        return runCatching { !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked }.getOrDefault(false)
    }

    private fun isCallActive(): Boolean =
        backgroundTokens.token != null ||
            conversation?.state?.value?.active == true ||
            call.value.active

    private fun isCallBusy(): Boolean =
        isCallActive() ||
            call.value.phase == Phase.Ending ||
            conversation?.state?.value?.phase == Phase.Ending

    private fun isCurrent(epochId: Long): Boolean = epoch == epochId

    private fun failConnect(epochId: Long, message: String) {
        if (!isCurrent(epochId)) return
        _state.update { it.copy(busy = false, error = message) }
    }
}
