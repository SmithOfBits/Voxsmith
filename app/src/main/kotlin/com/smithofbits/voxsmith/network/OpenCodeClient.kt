package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.PlaybackReason
import com.smithofbits.voxsmith.core.RemoteSession
import com.smithofbits.voxsmith.core.Request as CoreRequest
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.TurnTiming
import com.smithofbits.voxsmith.core.TurnUpdate
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.OkHttpClient

private const val RECONCILE_INTERVAL_MS = 3_000L
private const val ANCHOR_WAIT_MS = 200L
private const val MAX_ANCHOR_MISSES = 8
private const val MESSAGE_PAGE_LIMIT = "40"
private const val MAX_MESSAGE_PAGES = 5
private const val SESSION_PAGE_LIMIT = "50"
private const val SIGNAL_CHANNEL_CAPACITY = 16
private const val STREAMING_SERVER_VERSION = "2.6.7"
private const val STREAM_PROBE_TIMEOUT_MS = 2_000L
private const val PREVIEW_SAMPLE_INTERVAL_MS = 350L
private const val PREVIEW_REQUEST_TIMEOUT_MS = 1_500L
private const val PREVIEW_PAGE_LIMIT = "5"
private const val READINESS_POLL_INTERVAL_MS = 500L
private val REST_RETRY_DELAYS_MS = longArrayOf(150, 300, 600, 1200)

private class RestRetryFailure(val reason: String) : Exception(reason)

private data class ReadinessState(val busy: Boolean, val pending: List<CoreRequest>)

private data class PreviewHistory(val assistantId: String?, val compatible: Boolean)

private sealed interface HistoryOutcome {
    data object AnchorMissing : HistoryOutcome
    data object Running : HistoryOutcome
    data class Completed(val text: String, val preview: PreviewHistory) : HistoryOutcome
}

private sealed interface ProbeOutcome {
    data object Eligible : ProbeOutcome
    data class Fallback(val reason: PlaybackReason) : ProbeOutcome
}

private sealed interface VersionFetch {
    data class Parsed(val version: String) : VersionFetch
    data object Unsupported : VersionFetch
    data object Unavailable : VersionFetch
}

class OpenCodeClient private constructor(
    originInput: String,
    username: String,
    password: String,
    allowLoopback: Boolean,
) : RemoteSession {
    val origin: String = originInput
    private val transport: HttpTransport

    @Volatile
    private var verifiedVersion: String? = null

    init {
        val baseUrl = parseOrigin(originInput, allowLoopback)
        validateCredentials(username, password)
        transport = HttpTransport(
            baseUrl = baseUrl,
            authorization = Credentials.basic(username, password, Charsets.UTF_8),
            client = buildHttpClient(),
        )
    }

    constructor(origin: String, username: String, password: String) :
        this(origin, username, password, false)

    companion object {
        private val pairClient: OkHttpClient by lazy { buildHttpClient() }

        suspend fun pair(origin: String, code: String): String =
            withContext(Dispatchers.IO) { pairInternal(origin, code, allowLoopback = false) }

        internal suspend fun pairLoopback(origin: String, code: String): String =
            withContext(Dispatchers.IO) { pairInternal(origin, code, allowLoopback = true) }

        internal fun loopback(origin: String, username: String, password: String): OpenCodeClient =
            OpenCodeClient(origin, username, password, allowLoopback = true)

        private suspend fun pairInternal(origin: String, code: String, allowLoopback: Boolean): String {
            val baseUrl = parseOrigin(origin, allowLoopback)
            validatePairCode(code)
            val transport = HttpTransport(baseUrl, authorization = null, client = pairClient)
            val response = try {
                transport.request("GET", listOf("auth", "connect", code))
            } catch (failure: TransportException) {
                throw VoiceFailure(failure.userMessage)
            }
            if (response.code !in 200..299) throw pairStatusFailure(response.code)
            return parsePairToken(response.body)
        }
    }

    suspend fun test(): String = withContext(Dispatchers.IO) {
        try {
            val response = jsonRequest("GET", listOf("api", "info"))
            requireSuccess(response, Operation.INFO)
            val version = parseServerInfo(response.body)
            verifiedVersion = version
            version
        } catch (failure: VoiceFailure) {
            verifiedVersion = null
            throw failure
        }
    }

    suspend fun sessions(cursor: String? = null): SessionPage = withContext(Dispatchers.IO) {
        val effectiveCursor = cursor?.takeIf { it.isNotEmpty() }
        val query = if (effectiveCursor == null) {
            listOf(
                "limit" to SESSION_PAGE_LIMIT,
                "parentID" to "null",
                "archived" to "false",
                "order" to "desc",
            )
        } else {
            listOf(
                "cursor" to effectiveCursor,
                "limit" to SESSION_PAGE_LIMIT,
            )
        }
        val response = jsonRequest("GET", listOf("api", "session"), query = query)
        requireSuccess(response, Operation.SESSIONS)
        parseSessionPage(response.body)
    }

    override suspend fun check(sessionId: String) = withContext(Dispatchers.IO) {
        requireSessionId(sessionId)
        val response = jsonRequest("GET", listOf("api", "session", sessionId))
        requireSuccess(response, Operation.SESSION)
        if (parseSessionBusy(response.body, sessionId)) throw VoiceFailure("Session is busy.")
    }

    override suspend fun awaitInterruptionReady(sessionId: String, onWaiting: (CoreRequest?) -> Unit) {
        requireSessionId(sessionId)
        var lastNotified: CoreRequest? = null
        var notified = false
        var restRetries = 0
        while (true) {
            val state = try {
                withContext(Dispatchers.IO) {
                    val pending = fetchPendingRequests(sessionId, allowNotFound = false)
                    val response = safeTurnGet(
                        listOf("api", "session", sessionId),
                        operation = Operation.SESSION,
                    ) ?: throw protocolFailure()
                    ReadinessState(
                        busy = parseSessionBusy(response.body, sessionId),
                        pending = pending,
                    )
                }
            } catch (failure: RestRetryFailure) {
                restRetries += 1
                if (restRetries > REST_RETRY_DELAYS_MS.size) throw VoiceFailure(failure.reason)
                delay(REST_RETRY_DELAYS_MS[restRetries - 1])
                continue
            }
            restRetries = 0
            currentCoroutineContext().ensureActive()
            val request = state.pending.firstOrNull()
            if (!state.busy && request == null) {
                if (notified && lastNotified != null) onWaiting(null)
                return
            }
            if (!notified || request != lastNotified) {
                onWaiting(request)
                lastNotified = request
                notified = true
            }
            delay(READINESS_POLL_INTERVAL_MS)
        }
    }

    override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> =
        turn(sessionId, promptId, text, streaming = false, timing = TurnTiming())

    override fun turn(
        sessionId: String,
        promptId: String,
        text: String,
        streaming: Boolean,
        timing: TurnTiming,
    ): Flow<TurnUpdate> = channelFlow {
        requireSessionId(sessionId)
        requirePromptId(promptId)
        if (text.isBlank()) throw VoiceFailure("The prompt is empty.")
        timing.mark(TurnTiming.Point.SUBMIT)
        postPrompt(sessionId, promptId, text)

        val signals = Channel<EventSignal>(SIGNAL_CHANNEL_CAPACITY)
        val wake = WakeCoalescer(signals)
        val previewPolicy = if (streaming) PreviewPolicy(timing) else null
        val previewGate = if (streaming) CompletableDeferred<Boolean>() else null
        val display = TurnDisplayState()
        val sseJob = launch {
            runEventPump(transport, sessionId, signals, wake)
        }
        var previewJob: Job? = null
        try {
            display.waitingShown = true
            send(TurnUpdate.Waiting)
            if (previewPolicy != null && previewGate != null) {
                val policy = previewPolicy
                val gate = previewGate
                previewJob = launch {
                    runPreview(sessionId, promptId, policy, timing, gate) { update ->
                        send(update)
                    }
                }
            }
            val fallbackPreview: () -> Unit = {
                val policy = previewPolicy
                if (policy != null && !policy.shouldStop()) {
                    timing.fallback(PlaybackReason.RECONNECT)
                }
                previewPolicy?.fallback()
                previewGate?.complete(false)
                previewJob?.cancel()
            }
            var anchorMisses = 0
            var restRetries = 0
            while (currentCoroutineContext().isActive) {
                val waitMs = try {
                    val pages = if (anchorMisses == 0) 1 else MAX_MESSAGE_PAGES
                    val history = inspectHistory(sessionId, promptId, pages, timing)
                    when (history) {
                        is HistoryOutcome.Completed -> {
                            timing.mark(TurnTiming.Point.FINAL)
                            previewJob?.cancelAndJoin()
                            val exposedId = previewPolicy?.exposedMessageId()
                            val structurallyValid = exposedId == null ||
                                (history.preview.compatible && history.preview.assistantId == exposedId)
                            previewPolicy?.onFinal(structurallyValid)?.let { send(it) }
                            send(TurnUpdate.Finished(history.text))
                            return@channelFlow
                        }

                        HistoryOutcome.AnchorMissing -> {
                            anchorMisses += 1
                            if (anchorMisses > MAX_ANCHOR_MISSES) {
                                throw VoiceFailure("The prompt could not be confirmed.")
                            }
                            ANCHOR_WAIT_MS
                        }

                        HistoryOutcome.Running -> {
                            val pending = fetchPendingRequests(sessionId)
                            restRetries = 0
                            if (pending.isNotEmpty()) {
                                if (previewPolicy != null) {
                                    timing.fallback(PlaybackReason.PENDING_REQUEST)
                                }
                                val invalidated = previewPolicy?.disable()
                                previewGate?.complete(false)
                                previewJob?.cancelAndJoin()
                                invalidated?.let { send(it) }
                                display.applyPending(pending) { update -> send(update) }
                            } else {
                                display.applyPending(pending) { update -> send(update) }
                                previewGate?.complete(true)
                            }
                            display.restRecovered { update -> send(update) }
                            anchorMisses = 0
                            RECONCILE_INTERVAL_MS
                        }
                    }
                } catch (failure: RestRetryFailure) {
                    fallbackPreview()
                    restRetries += 1
                    if (restRetries > REST_RETRY_DELAYS_MS.size) throw VoiceFailure(failure.reason)
                    display.restFailed { update -> send(update) }
                    delayWithSignals(
                        REST_RETRY_DELAYS_MS[restRetries - 1],
                        signals,
                        display,
                        wake,
                        fallbackPreview,
                    ) { update -> send(update) }
                    continue
                }
                waitForSignal(waitMs, signals, display, wake, fallbackPreview) { update -> send(update) }
            }
        } finally {
            withContext(NonCancellable) {
                previewJob?.cancelAndJoin()
                sseJob.cancelAndJoin()
            }
            signals.close()
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun runPreview(
        sessionId: String,
        promptId: String,
        policy: PreviewPolicy,
        timing: TurnTiming,
        gate: CompletableDeferred<Boolean>,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        val probe = withTimeoutOrNull(STREAM_PROBE_TIMEOUT_MS) {
            checkStreamingEligible(sessionId)
        } ?: ProbeOutcome.Fallback(PlaybackReason.CHECK_UNAVAILABLE)
        if (!currentCoroutineContext().isActive) return
        if (probe is ProbeOutcome.Fallback) {
            timing.fallback(probe.reason)
            policy.fallback()
            return
        }
        if (!gate.await()) return
        if (!currentCoroutineContext().isActive) return
        if (policy.shouldStop()) return
        timing.eligible()
        while (currentCoroutineContext().isActive && !policy.shouldStop()) {
            val snapshot = withTimeoutOrNull(PREVIEW_REQUEST_TIMEOUT_MS) {
                fetchPreviewSnapshot(sessionId, promptId, timing)
            }
            if (snapshot == null) {
                if (!currentCoroutineContext().isActive) return
                timing.fallback(PlaybackReason.PREVIEW_UNAVAILABLE)
                policy.fallback()
                break
            }
            policy.onSnapshot(snapshot)?.let { emit(it) }
            if (policy.shouldStop()) break
            delay(PREVIEW_SAMPLE_INTERVAL_MS)
        }
    }

    private suspend fun checkStreamingEligible(sessionId: String): ProbeOutcome {
        val version = verifiedVersion ?: when (val fetched = fetchStreamingVersion()) {
            is VersionFetch.Parsed -> fetched.version
            VersionFetch.Unsupported -> return ProbeOutcome.Fallback(PlaybackReason.UNSUPPORTED_SERVER)
            VersionFetch.Unavailable -> return ProbeOutcome.Fallback(PlaybackReason.CHECK_UNAVAILABLE)
        }
        if (version != STREAMING_SERVER_VERSION) {
            return ProbeOutcome.Fallback(PlaybackReason.UNSUPPORTED_SERVER)
        }
        return when (contextToolCheck(sessionId)) {
            StreamingUsageCheck.ELIGIBLE -> ProbeOutcome.Eligible
            StreamingUsageCheck.TOOLS_AVAILABLE -> ProbeOutcome.Fallback(PlaybackReason.TOOLS_AVAILABLE)
            StreamingUsageCheck.CHECK_UNAVAILABLE -> ProbeOutcome.Fallback(PlaybackReason.CHECK_UNAVAILABLE)
        }
    }

    private suspend fun fetchStreamingVersion(): VersionFetch {
        val response = try {
            transport.request("GET", listOf("api", "info"))
        } catch (_: TransportException) {
            return VersionFetch.Unavailable
        }
        streamingSecureFailure(response.code)?.let { throw it }
        if (response.code !in 200..299) return VersionFetch.Unavailable
        val version = try {
            parseServerInfo(response.body)
        } catch (_: VoiceFailure) {
            val reported = reportedServerVersion(response.body)
            return if (reported != null && isNumericVersion(reported) && !isV2Version(reported)) {
                VersionFetch.Unsupported
            } else {
                VersionFetch.Unavailable
            }
        }
        verifiedVersion = version
        return VersionFetch.Parsed(version)
    }

    private suspend fun contextToolCheck(sessionId: String): StreamingUsageCheck {
        val response = try {
            transport.request(
                "GET",
                listOf("api", "experimental", "session", sessionId, "context", "usage"),
                query = listOf("topItems" to "1", "includeText" to "false"),
            )
        } catch (_: TransportException) {
            return StreamingUsageCheck.CHECK_UNAVAILABLE
        }
        streamingSecureFailure(response.code)?.let { throw it }
        if (response.code !in 200..299) return StreamingUsageCheck.CHECK_UNAVAILABLE
        return classifyStreamingEligibility(response.body, sessionId)
    }

    private suspend fun fetchPreviewSnapshot(
        sessionId: String,
        promptId: String,
        timing: TurnTiming,
    ): PreviewSnapshot? {
        val response = try {
            transport.request(
                "GET",
                listOf("api", "session", sessionId, "message"),
                query = listOf("order" to "desc", "limit" to PREVIEW_PAGE_LIMIT),
            )
        } catch (_: TransportException) {
            return null
        }
        streamingSecureFailure(response.code)?.let { throw it }
        if (response.code !in 200..299) return null
        val page = try {
            parseMessagesPage(response.body)
        } catch (_: VoiceFailure) {
            return null
        }
        if (hasExecutedToolBeforeIdle(page.messages, promptId)) timing.toolExecution()
        return extractPreviewSnapshot(page.messages, promptId) {
            timing.mark(TurnTiming.Point.FIRST_TEXT)
        }
    }

    private fun streamingSecureFailure(code: Int): VoiceFailure? = when {
        code == 401 || code == 403 -> VoiceFailure("Authentication failed.")
        code in 300..399 -> VoiceFailure("The server attempted a redirect.")
        else -> null
    }

    override suspend fun reply(sessionId: String, request: CoreRequest, answer: String) =
        withContext(Dispatchers.IO) {
            requireSessionId(sessionId)
            requireRequestId(request.id)
            when (request.kind) {
                RequestKind.PERMISSION -> {
                    if (answer != "once" && answer != "reject") {
                        throw VoiceFailure("Unsupported permission decision.")
                    }
                    val body = buildJsonObject { put("decision", answer) }.toString()
                    val response = jsonRequest(
                        method = "POST",
                        path = listOf("api", "session", sessionId, "permission", request.id, "reply"),
                        body = body,
                    )
                    requireSuccess(response, Operation.REPLY)
                }

                RequestKind.QUESTION -> {
                    val fieldKey = request.fieldKey?.takeIf { it.isNotBlank() }
                        ?: throw VoiceFailure("This request cannot be answered by voice.")
                    if (!request.custom && request.options.isNotEmpty() && answer !in request.options) {
                        throw VoiceFailure("Choose one of the available options.")
                    }
                    val body = buildJsonObject {
                        put("answer", buildJsonObject { put(fieldKey, answer) })
                    }.toString()
                    val response = jsonRequest(
                        method = "POST",
                        path = listOf("api", "session", sessionId, "form", request.id, "reply"),
                        body = body,
                    )
                    requireSuccess(response, Operation.REPLY)
                }

                RequestKind.EXTERNAL -> throw VoiceFailure("Complete this request in another OpenCode client.")
            }
        }

    private suspend fun jsonRequest(
        method: String,
        path: List<String>,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        uncertainMessage: String? = null,
    ): HttpResponse = try {
        transport.request(method, path, query, body, uncertainMessage)
    } catch (failure: TransportException) {
        throw VoiceFailure(failure.userMessage)
    }

    private suspend fun postPrompt(sessionId: String, promptId: String, text: String) {
        val body = buildJsonObject {
            put("id", promptId)
            put("text", text)
        }.toString()
        val response = jsonRequest(
            method = "POST",
            path = listOf("api", "session", sessionId, "prompt"),
            body = body,
            uncertainMessage = PROMPT_UNCERTAIN,
        )
        if (response.code !in 200..299) throw statusFailure(response.code, Operation.PROMPT)
        val ack = try {
            parsePromptAck(response.body)
        } catch (_: VoiceFailure) {
            throw VoiceFailure(PROMPT_UNCERTAIN)
        }
        if (ack.id != promptId || ack.sessionId != sessionId || ack.type != "user") {
            throw VoiceFailure(PROMPT_UNCERTAIN)
        }
    }

    private suspend fun safeTurnGet(
        path: List<String>,
        query: List<Pair<String, String>> = emptyList(),
        operation: Operation,
        allowNotFound: Boolean = false,
    ): HttpResponse? {
        val response = try {
            transport.request("GET", path, query)
        } catch (failure: TransportException) {
            throw RestRetryFailure(failure.userMessage)
        }
        if (response.code in 200..299) return response
        if (response.code == 404 && allowNotFound) return null
        if (isTransientStatus(response.code)) throw RestRetryFailure("The server is temporarily unavailable.")
        throw statusFailure(response.code, operation)
    }

    private suspend fun fetchPendingRequests(sessionId: String, allowNotFound: Boolean = true): List<CoreRequest> {
        val permissionResponse = safeTurnGet(
            listOf("api", "session", sessionId, "permission"),
            operation = Operation.REQUEST,
            allowNotFound = allowNotFound,
        )
        val permissions = permissionResponse?.let { parsePermissions(it.body, sessionId) } ?: emptyList()
        val formResponse = safeTurnGet(
            listOf("api", "session", sessionId, "form"),
            operation = Operation.REQUEST,
            allowNotFound = allowNotFound,
        )
        val forms = formResponse?.let { parseForms(it.body, sessionId) } ?: emptyList()
        return permissions + forms
    }

    private suspend fun inspectHistory(
        sessionId: String,
        promptId: String,
        maxPages: Int,
        timing: TurnTiming,
    ): HistoryOutcome {
        val newer = ArrayList<WireMessage>()
        var cursor: String? = null
        var anchorFound = false
        var pages = 0
        while (pages < maxPages) {
            val query = if (cursor == null) {
                listOf("order" to "desc", "limit" to MESSAGE_PAGE_LIMIT)
            } else {
                listOf("cursor" to cursor, "limit" to MESSAGE_PAGE_LIMIT)
            }
            val response = safeTurnGet(
                listOf("api", "session", sessionId, "message"),
                query = query,
                operation = Operation.HISTORY,
            ) ?: throw protocolFailure()
            val page = parseMessagesPage(response.body)
            for (message in page.messages) {
                if (message.id == promptId) {
                    if (message.type != "user") throw protocolFailure()
                    anchorFound = true
                    break
                }
                newer += message
            }
            pages += 1
            if (anchorFound || page.messages.isEmpty() || page.next.isNullOrEmpty()) break
            cursor = page.next
        }
        if (!anchorFound) return HistoryOutcome.AnchorMissing

        var finalText: String? = null
        var previewAssistantId: String? = null
        var previewAssistantCount = 0
        var previewCompatible = true
        for (message in newer.asReversed()) {
            when (message.type) {
                "user" -> throw VoiceFailure("This turn stopped because another message arrived.")
                "assistant" -> {
                    if (message.toolExecuted) timing.toolExecution()
                    if (isRunningPartialText(message)) timing.incrementalText()
                    if (message.textParts.any { it.isNotBlank() }) {
                        timing.mark(TurnTiming.Point.FIRST_TEXT)
                    }
                    previewAssistantCount += 1
                    if (previewAssistantCount == 1) {
                        previewAssistantId = message.id
                    } else {
                        previewCompatible = false
                    }
                    if (!isPreviewSafeAssistant(message)) previewCompatible = false
                    if (isFinalAssistant(message)) {
                        val text = message.textParts.joinToString("\n").trim()
                        if (text.isNotBlank()) finalText = text
                    }
                }

                "idle" -> {
                    val preview = PreviewHistory(
                        assistantId = if (previewAssistantCount == 1) previewAssistantId else null,
                        compatible = previewCompatible && previewAssistantCount == 1,
                    )
                    return when (message.outcome) {
                        "succeeded" -> HistoryOutcome.Completed(
                            finalText ?: throw VoiceFailure("The turn finished without a final response."),
                            preview,
                        )

                        "failed" -> throw VoiceFailure("The turn failed.")
                        "interrupted" -> throw VoiceFailure("The turn was interrupted.")
                        else -> throw protocolFailure()
                    }
                }

                else -> previewCompatible = false
            }
        }
        return HistoryOutcome.Running
    }

    private suspend fun waitForSignal(
        timeoutMs: Long,
        signals: Channel<EventSignal>,
        display: TurnDisplayState,
        wake: WakeCoalescer,
        onReconnect: () -> Unit,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        val signal = withTimeoutOrNull(timeoutMs) { signals.receiveCatching().getOrNull() }
        handleSignal(signal, display, wake, onReconnect, emit)
    }

    private suspend fun delayWithSignals(
        delayMs: Long,
        signals: Channel<EventSignal>,
        display: TurnDisplayState,
        wake: WakeCoalescer,
        onReconnect: () -> Unit,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        val deadline = System.nanoTime() + delayMs * 1_000_000
        while (currentCoroutineContext().isActive) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) return
            val remainingMs = (remainingNanos / 1_000_000).coerceAtLeast(1)
            val signal = withTimeoutOrNull(remainingMs) { signals.receiveCatching().getOrNull() }
            if (signal == null) return
            handleSignal(signal, display, wake, onReconnect, emit)
        }
    }

    private suspend fun handleSignal(
        signal: EventSignal?,
        display: TurnDisplayState,
        wake: WakeCoalescer,
        onReconnect: () -> Unit,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        when (signal) {
            is EventSignal.Fatal -> throw signal.failure
            EventSignal.Disconnected -> {
                onReconnect()
                display.streamDisconnected(emit)
            }

            EventSignal.Connected -> display.streamConnected(emit)
            EventSignal.Stopped -> {
                onReconnect()
                display.streamStopped(emit)
            }

            EventSignal.Wake -> wake.consume()
            null -> Unit
        }
    }
}

private class TurnDisplayState {
    var streamDown = false
    var restDown = false
    var reconnectingShown = false
    var waitingShown = false
    var currentRequestId: String? = null
    var currentRequest: CoreRequest? = null

    private val reconnecting: Boolean get() = streamDown || restDown

    suspend fun streamDisconnected(emit: suspend (TurnUpdate) -> Unit) {
        if (streamDown) return
        streamDown = true
        syncReconnect(emit)
    }

    suspend fun streamConnected(emit: suspend (TurnUpdate) -> Unit) {
        if (!streamDown) return
        streamDown = false
        clearStaleRequestOnStreamRecovery()
        syncReconnect(emit)
    }

    suspend fun streamStopped(emit: suspend (TurnUpdate) -> Unit) {
        if (!streamDown) return
        streamDown = false
        clearStaleRequestOnStreamRecovery()
        syncReconnect(emit)
    }

    private fun clearStaleRequestOnStreamRecovery() {
        if (!restDown) {
            currentRequestId = null
            currentRequest = null
        }
    }

    suspend fun restFailed(emit: suspend (TurnUpdate) -> Unit) {
        if (restDown) return
        restDown = true
        syncReconnect(emit)
    }

    suspend fun restRecovered(emit: suspend (TurnUpdate) -> Unit) {
        if (!restDown) return
        restDown = false
        syncReconnect(emit)
    }

    private suspend fun syncReconnect(emit: suspend (TurnUpdate) -> Unit) {
        if (reconnecting) {
            if (!reconnectingShown) {
                reconnectingShown = true
                waitingShown = false
                emit(TurnUpdate.Reconnecting)
            }
        } else if (reconnectingShown) {
            reconnectingShown = false
            val request = currentRequest
            if (request != null) {
                waitingShown = false
                emit(TurnUpdate.Attention(request))
            } else {
                emitWaitingIfNeeded(emit)
            }
        }
    }

    suspend fun applyPending(pending: List<CoreRequest>, emit: suspend (TurnUpdate) -> Unit) {
        val currentId = currentRequestId
        val hadRequest = currentRequest != null
        if (currentId != null) {
            val matching = pending.firstOrNull { it.id == currentId }
            if (matching == null) {
                currentRequestId = null
                currentRequest = null
            } else {
                if (matching != currentRequest) {
                    currentRequest = matching
                    waitingShown = false
                    if (!reconnecting) emit(TurnUpdate.Attention(matching))
                }
                return
            }
        }
        val next = pending.firstOrNull()
        if (next != null) {
            currentRequestId = next.id
            currentRequest = next
            waitingShown = false
            if (!reconnecting) emit(TurnUpdate.Attention(next))
        } else if (hadRequest) {
            if (reconnecting) {
                waitingShown = false
            } else {
                emitWaitingIfNeeded(emit)
            }
        }
    }

    private suspend fun emitWaitingIfNeeded(emit: suspend (TurnUpdate) -> Unit) {
        if (reconnecting) {
            waitingShown = false
            return
        }
        if (!waitingShown) {
            waitingShown = true
            emit(TurnUpdate.Waiting)
        }
    }
}
