package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.VoiceFailure
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal sealed interface EventSignal {
    data object Wake : EventSignal
    data object Connected : EventSignal
    data object Disconnected : EventSignal
    data object Stopped : EventSignal
    data class Fatal(val failure: VoiceFailure) : EventSignal
}

internal class WakeCoalescer(private val signals: Channel<EventSignal>) {
    private val queued = AtomicBoolean(false)

    fun wake() {
        if (queued.compareAndSet(false, true) && signals.trySend(EventSignal.Wake).isFailure) {
            queued.set(false)
        }
    }

    fun consume() {
        queued.set(false)
    }
}

private val EVENT_TYPES = listOf(
    "session.execution.succeeded",
    "session.execution.failed",
    "session.execution.interrupted",
    "session.permissions",
    "permission.asked",
    "permission.replied",
    "form.created",
    "form.replied",
    "form.cancelled",
)

private val WAKE_TYPES = EVENT_TYPES.toSet()

private const val MAX_RECONNECTS = 5
private const val INITIAL_BACKOFF_MS = 100L
private const val MAX_BACKOFF_MS = 1000L

private class StreamStatusFailure(val status: Int) : Exception()

internal suspend fun runEventPump(
    transport: HttpTransport,
    sessionId: String,
    signals: Channel<EventSignal>,
    wake: WakeCoalescer,
) {
    var attempts = 0
    while (currentCoroutineContext().isActive) {
        try {
            openEventStream(transport, sessionId, signals, wake)
            signals.trySend(EventSignal.Disconnected)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: VoiceFailure) {
            signals.trySend(EventSignal.Fatal(failure))
            return
        } catch (status: StreamStatusFailure) {
            if (status.status == 401 || status.status == 403) {
                signals.trySend(EventSignal.Fatal(VoiceFailure("Authentication failed.")))
                return
            }
            if (status.status in 300..399) {
                signals.trySend(EventSignal.Fatal(VoiceFailure("The server attempted a redirect.")))
                return
            }
            signals.trySend(EventSignal.Disconnected)
        } catch (_: IOException) {
            signals.trySend(EventSignal.Disconnected)
        } catch (_: Exception) {
            signals.trySend(EventSignal.Disconnected)
        }
        attempts += 1
        if (attempts > MAX_RECONNECTS) {
            signals.trySend(EventSignal.Stopped)
            return
        }
        val backoff = (INITIAL_BACKOFF_MS shl (attempts - 1)).coerceAtMost(MAX_BACKOFF_MS)
        delay(backoff)
    }
}

private suspend fun openEventStream(
    transport: HttpTransport,
    sessionId: String,
    signals: Channel<EventSignal>,
    wake: WakeCoalescer,
) = suspendCancellableCoroutine<Unit> { continuation ->
    val call = transport.eventCall(transport.eventRequest(EVENT_TYPES))
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : okhttp3.Callback {
        override fun onFailure(call: okhttp3.Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
            var failure: Throwable? = null
            try {
                response.use { r ->
                    if (r.code !in 200..299) throw StreamStatusFailure(r.code)
                    if (!continuation.isActive || call.isCanceled()) return@use
                    signals.trySend(EventSignal.Connected)
                    val source = r.body.source()
                    val data = StringBuilder()
                    var hasData = false
                    while (continuation.isActive && !call.isCanceled()) {
                        val line = try {
                            if (source.exhausted()) break
                            source.readUtf8LineStrict(MAX_EVENT_LINE_BYTES)
                        } catch (_: EOFException) {
                            if (!source.exhausted()) {
                                throw VoiceFailure("The server sent an oversized event.")
                            }
                            break
                        }
                        if (line.isEmpty()) {
                            if (hasData) {
                                val payload = data.toString()
                                data.setLength(0)
                                hasData = false
                                processEventFrame(payload, sessionId, wake)
                            }
                            continue
                        }
                        if (line.startsWith(":")) continue
                        val colon = line.indexOf(':')
                        val field = if (colon >= 0) line.substring(0, colon) else line
                        var value = if (colon >= 0) line.substring(colon + 1) else ""
                        if (value.startsWith(" ")) value = value.substring(1)
                        if (field == "data") {
                            if (hasData) data.append('\n')
                            if (data.length.toLong() + value.length.toLong() > MAX_EVENT_LINE_BYTES) {
                                throw VoiceFailure("The server sent an oversized event.")
                            }
                            data.append(value)
                            hasData = true
                        }
                    }
                    if (hasData && continuation.isActive && !call.isCanceled()) {
                        processEventFrame(data.toString(), sessionId, wake)
                    }
                }
            } catch (e: VoiceFailure) {
                failure = e
            } catch (e: StreamStatusFailure) {
                failure = e
            } catch (e: IOException) {
                failure = e
            } catch (e: Exception) {
                failure = e
            }
            if (continuation.isActive) {
                val error = failure
                if (error != null) continuation.resumeWithException(error) else continuation.resume(Unit)
            }
        }
    })
}

private fun processEventFrame(payload: String, sessionId: String, wake: WakeCoalescer) {
    val root = try {
        Json.parseToJsonElement(payload) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return
    val tag = root["_tag"]
    if (tag != null && tag !is JsonNull) {
        throw VoiceFailure("The server reported an event stream error.")
    }
    val type = root.stringOrNull("type") ?: return
    if (type !in WAKE_TYPES) return
    val data = root["data"] as? JsonObject ?: return
    if (type == "session.execution.interrupted" && data.stringOrNull("reason") == "superseded") return
    val eventSessionId = if (type == "form.created") {
        (data["form"] as? JsonObject)?.stringOrNull("sessionID")
    } else {
        data.stringOrNull("sessionID")
    }
    if (eventSessionId != null && eventSessionId == sessionId) wake.wake()
}
