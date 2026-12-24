package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.VoiceFailure
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

internal const val PROMPT_UNCERTAIN = "The prompt could not be confirmed. It will not be retried."

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

internal class HttpResponse(val code: Int, val body: ByteArray)

internal class TransportException(val userMessage: String) : Exception(userMessage)

internal enum class Operation { INFO, SESSIONS, SESSION, HISTORY, REQUEST, PROMPT, REPLY }

internal fun buildHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .followSslRedirects(false)
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .writeTimeout(20, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS)
    .addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code == 503 && response.header("Retry-After") != null) {
            response.newBuilder().removeHeader("Retry-After").build()
        } else {
            response
        }
    }
    .build()

private class OneShotBody(
    private val bytes: ByteArray,
    private val mediaType: okhttp3.MediaType?,
) : RequestBody() {
    override fun contentType(): okhttp3.MediaType? = mediaType
    override fun contentLength(): Long = bytes.size.toLong()
    override fun isOneShot(): Boolean = true
    override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }
}

internal class HttpTransport(
    private val baseUrl: HttpUrl,
    private val authorization: String?,
    private val client: OkHttpClient,
) {
    private val eventClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    fun eventRequest(types: List<String>): Request {
        val builder = Request.Builder()
            .url(urlFor(listOf("api", "event"), types.map { "types" to it }))
            .get()
            .header("Accept", "text/event-stream")
        if (authorization != null) builder.header("Authorization", authorization)
        return builder.build()
    }

    fun eventCall(request: Request): Call = eventClient.newCall(request)

    suspend fun request(
        method: String,
        path: List<String>,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        uncertainMessage: String? = null,
    ): HttpResponse {
        val builder = Request.Builder()
            .url(urlFor(path, query))
            .header("Accept", "application/json")
        if (authorization != null) builder.header("Authorization", authorization)
        val requestBody = when {
            body != null -> OneShotBody(body.toByteArray(Charsets.UTF_8), JSON_MEDIA_TYPE)
            method == "POST" -> OneShotBody(ByteArray(0), null)
            else -> null
        }
        builder.method(method, requestBody)
        return executeJson(builder.build(), uncertainMessage)
    }

    private fun urlFor(path: List<String>, query: List<Pair<String, String>>): HttpUrl {
        val builder = baseUrl.newBuilder()
        for (segment in path) builder.addPathSegment(segment)
        for ((name, value) in query) builder.addQueryParameter(name, value)
        return builder.build()
    }

    private suspend fun executeJson(request: Request, uncertainMessage: String?): HttpResponse =
        try {
            executeCall(client.newCall(request), MAX_RESPONSE_BYTES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: NetworkFailure) {
            throw TransportException(uncertainMessage ?: "Could not reach the OpenCode server.")
        } catch (_: TooLargeFailure) {
            throw TransportException(uncertainMessage ?: "The server response was too large.")
        }
}

private class NetworkFailure : Exception()

private class TooLargeFailure : Exception()

private suspend fun executeCall(call: Call, maxBytes: Long): HttpResponse =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(NetworkFailure())
            }

            override fun onResponse(call: Call, response: Response) {
                var result: HttpResponse? = null
                var failure: Throwable? = null
                try {
                    response.use { r ->
                        val body = r.body
                        if (body.contentLength() > maxBytes) throw TooLargeFailure()
                        val source = body.source()
                        if (source.request(maxBytes + 1)) throw TooLargeFailure()
                        result = HttpResponse(r.code, source.readByteArray())
                    }
                } catch (e: TooLargeFailure) {
                    failure = e
                } catch (e: IOException) {
                    failure = NetworkFailure()
                } catch (_: OutOfMemoryError) {
                    failure = TooLargeFailure()
                } catch (_: Exception) {
                    failure = NetworkFailure()
                }
                if (continuation.isActive) {
                    val value = result
                    val error = failure
                    if (error != null) {
                        continuation.resumeWithException(error)
                    } else if (value != null) {
                        continuation.resume(value)
                    } else {
                        continuation.resumeWithException(NetworkFailure())
                    }
                }
            }
        })
    }

internal fun requireSuccess(response: HttpResponse, operation: Operation) {
    if (response.code !in 200..299) throw statusFailure(response.code, operation)
}

internal fun isTransientStatus(code: Int): Boolean =
    code == 408 || code == 425 || code == 429 || code in 500..599

internal fun statusFailure(code: Int, operation: Operation): VoiceFailure {
    if (code == 401 || code == 403) return VoiceFailure("Authentication failed.")
    if (code in 300..399) return VoiceFailure("The server attempted a redirect.")
    return when (operation) {
        Operation.PROMPT -> when (code) {
            404 -> VoiceFailure("Session not found.")
            409 -> VoiceFailure("The session is busy or the prompt conflicted.")
            400, 422 -> VoiceFailure("The server rejected the prompt.")
            else -> VoiceFailure(PROMPT_UNCERTAIN)
        }

        Operation.REPLY -> when (code) {
            404 -> VoiceFailure("The request is no longer available.")
            409 -> VoiceFailure("The request was already resolved.")
            400, 422 -> VoiceFailure("The server rejected the answer.")
            else -> VoiceFailure("The answer could not be sent (HTTP $code).")
        }

        Operation.SESSION, Operation.HISTORY -> when (code) {
            404 -> VoiceFailure("Session not found.")
            409 -> VoiceFailure("The session is busy.")
            else -> VoiceFailure("The session request failed (HTTP $code).")
        }

        Operation.REQUEST -> when (code) {
            404 -> VoiceFailure("Session not found.")
            else -> VoiceFailure("The request could not be loaded (HTTP $code).")
        }

        Operation.SESSIONS, Operation.INFO -> when (code) {
            404 -> VoiceFailure("The server endpoint was not found.")
            else -> VoiceFailure("The server request failed (HTTP $code).")
        }
    }
}

internal fun pairStatusFailure(code: Int): VoiceFailure {
    if (code in 300..399) return VoiceFailure("The server attempted a redirect.")
    return when (code) {
        400, 401, 403 -> VoiceFailure("Pairing code is invalid or expired.")
        404 -> VoiceFailure("Pairing is not supported by this server.")
        429, 503 -> VoiceFailure("The server is temporarily unavailable.")
        else -> VoiceFailure("Pairing failed (HTTP $code).")
    }
}
