package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.RemoteSession
import com.smithofbits.voxsmith.core.Request as CoreRequest
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.TurnUpdate
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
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
private val REST_RETRY_DELAYS_MS = longArrayOf(150, 300, 600, 1200)

private class RestRetryFailure(val reason: String) : Exception(reason)

private sealed interface HistoryOutcome {
    data object AnchorMissing : HistoryOutcome
    data object Running : HistoryOutcome
    data class Completed(val text: String) : HistoryOutcome
}

class OpenCodeClient private constructor(
    originInput: String,
    username: String,
    password: String,
    allowLoopback: Boolean,
) : RemoteSession {
    val origin: String = originInput
    private val transport: HttpTransport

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
        val response = jsonRequest("GET", listOf("api", "info"))
        requireSuccess(response, Operation.INFO)
        parseServerInfo(response.body)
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

    override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> = channelFlow {
        requireSessionId(sessionId)
        requirePromptId(promptId)
        if (text.isBlank()) throw VoiceFailure("The prompt is empty.")
        postPrompt(sessionId, promptId, text)

        val signals = Channel<EventSignal>(Channel.UNLIMITED)
        val wake = WakeCoalescer(signals)
        val display = TurnDisplayState()
        val sseJob = launch { runEventPump(transport, sessionId, signals, wake) }
        try {
            display.waitingShown = true
            send(TurnUpdate.Waiting)
            var anchorMisses = 0
            var restRetries = 0
            while (currentCoroutineContext().isActive) {
                val waitMs = try {
                    val pages = if (anchorMisses == 0) 1 else MAX_MESSAGE_PAGES
                    val history = inspectHistory(sessionId, promptId, pages)
                    when (history) {
                        is HistoryOutcome.Completed -> {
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
                            display.applyPending(pending) { update -> send(update) }
                            display.restRecovered { update -> send(update) }
                            anchorMisses = 0
                            RECONCILE_INTERVAL_MS
                        }
                    }
                } catch (failure: RestRetryFailure) {
                    restRetries += 1
                    if (restRetries > REST_RETRY_DELAYS_MS.size) throw VoiceFailure(failure.reason)
                    display.restFailed { update -> send(update) }
                    delayWithSignals(REST_RETRY_DELAYS_MS[restRetries - 1], signals, display, wake) { update ->
                        send(update)
                    }
                    continue
                }
                waitForSignal(waitMs, signals, display, wake) { update -> send(update) }
            }
        } finally {
            sseJob.cancel()
            signals.close()
        }
    }.flowOn(Dispatchers.IO)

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

    private suspend fun fetchPendingRequests(sessionId: String): List<CoreRequest> {
        val permissionResponse = safeTurnGet(
            listOf("api", "session", sessionId, "permission"),
            operation = Operation.REQUEST,
            allowNotFound = true,
        )
        val permissions = permissionResponse?.let { parsePermissions(it.body, sessionId) } ?: emptyList()
        val formResponse = safeTurnGet(
            listOf("api", "session", sessionId, "form"),
            operation = Operation.REQUEST,
            allowNotFound = true,
        )
        val forms = formResponse?.let { parseForms(it.body, sessionId) } ?: emptyList()
        return permissions + forms
    }

    private suspend fun inspectHistory(
        sessionId: String,
        promptId: String,
        maxPages: Int,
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
        for (message in newer.asReversed()) {
            when (message.type) {
                "user" -> throw VoiceFailure("This turn stopped because another message arrived.")
                "assistant" -> {
                    if (isFinalAssistant(message)) {
                        val text = message.textParts.joinToString("\n").trim()
                        if (text.isNotBlank()) finalText = text
                    }
                }

                "idle" -> return when (message.outcome) {
                    "succeeded" -> HistoryOutcome.Completed(
                        finalText ?: throw VoiceFailure("The turn finished without a final response."),
                    )

                    "failed" -> throw VoiceFailure("The turn failed.")
                    "interrupted" -> throw VoiceFailure("The turn was interrupted.")
                    else -> throw protocolFailure()
                }

                else -> Unit
            }
        }
        return HistoryOutcome.Running
    }

    private suspend fun waitForSignal(
        timeoutMs: Long,
        signals: Channel<EventSignal>,
        display: TurnDisplayState,
        wake: WakeCoalescer,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        val signal = withTimeoutOrNull(timeoutMs) { signals.receiveCatching().getOrNull() }
        handleSignal(signal, display, wake, emit)
    }

    private suspend fun delayWithSignals(
        delayMs: Long,
        signals: Channel<EventSignal>,
        display: TurnDisplayState,
        wake: WakeCoalescer,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        val deadline = System.nanoTime() + delayMs * 1_000_000
        while (currentCoroutineContext().isActive) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) return
            val remainingMs = (remainingNanos / 1_000_000).coerceAtLeast(1)
            val signal = withTimeoutOrNull(remainingMs) { signals.receiveCatching().getOrNull() }
            if (signal == null) return
            handleSignal(signal, display, wake, emit)
        }
    }

    private suspend fun handleSignal(
        signal: EventSignal?,
        display: TurnDisplayState,
        wake: WakeCoalescer,
        emit: suspend (TurnUpdate) -> Unit,
    ) {
        when (signal) {
            is EventSignal.Fatal -> throw signal.failure
            EventSignal.Disconnected -> display.streamDisconnected(emit)
            EventSignal.Connected -> display.streamConnected(emit)
            EventSignal.Stopped -> display.streamStopped(emit)
            EventSignal.Wake -> wake.consume()
            null -> Unit
        }
    }
}

private fun isFinalAssistant(message: WireMessage): Boolean =
    message.completed && !message.hasError &&
        message.finish != "tool-calls" && message.finish != "error" && message.finish != "content-filter"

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
