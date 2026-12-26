package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.PlaybackReason
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.TurnTiming
import com.smithofbits.voxsmith.core.TurnUpdate
import com.smithofbits.voxsmith.core.VoiceFailure
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class OpenCodeClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun origin(): String = "http://127.0.0.1:${server.port}"

    private fun client(password: String = "secret"): OpenCodeClient =
        OpenCodeClient.loopback(origin(), "opencode", password)

    private class RoutingDispatcher(
        private val route: (RecordedRequest) -> MockResponse,
    ) : Dispatcher() {
        val requests = CopyOnWriteArrayList<RecordedRequest>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request
            return route(request)
        }
    }

    private fun install(route: (RecordedRequest) -> MockResponse): RoutingDispatcher {
        val dispatcher = RoutingDispatcher(route)
        server.dispatcher = dispatcher
        return dispatcher
    }

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    private fun promptAck(id: String = "msg_prompt_1", sessionId: String = "ses_1"): MockResponse =
        json("""{"data":{"id":"$id","sessionID":"$sessionId","type":"user"}}""")

    private fun sse(vararg frames: String): MockResponse {
        val body = buildString {
            for (frame in frames) {
                append("data: ").append(frame).append("\n\n")
            }
            append(": heartbeat\n\n")
        }
        return MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "text/event-stream")
            .body(body)
            .build()
    }

    private class HeldSseBody(
        initial: String = ": open\n\n",
        private val trailer: String = ": end\n\n",
    ) : MockResponseBody {
        private val release = CountDownLatch(1)
        private val initialBytes = initial.toByteArray(Charsets.UTF_8)
        private val trailerBytes = trailer.toByteArray(Charsets.UTF_8)
        override val contentLength: Long = (initialBytes.size + trailerBytes.size).toLong()

        override fun writeTo(sink: BufferedSink) {
            sink.write(initialBytes)
            sink.flush()
            release.await(10, TimeUnit.SECONDS)
            sink.write(trailerBytes)
            sink.flush()
        }

        fun close() = release.countDown()
    }

    private fun heldSse(body: HeldSseBody): MockResponse =
        MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "text/event-stream")
            .body(body)
            .build()

    private class HeldJsonBody(
        private val release: CountDownLatch,
        private val body: String,
    ) : MockResponseBody {
        private val bytes = body.toByteArray(Charsets.UTF_8)
        override val contentLength: Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
            release.await(10, TimeUnit.SECONDS)
            sink.write(bytes)
            sink.flush()
        }
    }

    private class GateCase(
        val label: String,
        val info: () -> MockResponse,
        val usage: (() -> MockResponse)?,
        val expectContext: Boolean,
    )

    private class ProbeDiagnosticsCase(
        val label: String,
        val info: (() -> MockResponse)? = null,
        val usage: (() -> MockResponse)? = null,
        val expected: PlaybackReason,
    )

    private class FinalCase(
        val label: String,
        val history: () -> MockResponse,
        val finalText: String,
        val invalidates: Boolean,
    )

    private fun serverInfo(version: String = "2.6.7"): MockResponse =
        json("""{"version":"$version","pid":7,"urls":["https://example.com"],"paths":{"tmp":"/tmp/opencode"}}""")

    private fun contextUsage(
        sessionId: String = "ses_1",
        source: String = "live",
        tools: String = "[]",
    ): MockResponse =
        json("""{"data":{"sessionID":"$sessionId","prompt":{"source":"$source","tools":$tools}}}""")

    private fun messagePage(vararg messages: String): MockResponse =
        json("""{"data":[${messages.joinToString(",")}],"cursor":{"next":null}}""")

    private fun userMsg(id: String = "msg_prompt_1"): String =
        """{"id":"$id","type":"user","text":"hello"}"""

    private fun idleMsg(outcome: String = "succeeded"): String =
        """{"id":"msg_idle_1","type":"idle","outcome":"$outcome"}"""

    private fun assistantMsg(
        id: String = "msg_a",
        content: String = """[{"type":"text","text":"Hi"}]""",
        completed: Boolean = false,
        finish: String? = null,
        extra: String = "",
    ): String = buildString {
        append("{\"id\":\"").append(id).append("\",\"type\":\"assistant\",\"time\":")
        append(if (completed) "{\"created\":1,\"completed\":2}" else "{\"created\":1}")
        if (finish != null) append(",\"finish\":\"").append(finish).append("\"")
        if (extra.isNotEmpty()) append(',').append(extra)
        append(",\"content\":").append(content).append("}")
    }

    private fun redirect(): MockResponse =
        MockResponse.Builder().code(302).addHeader("Location", "/login").body("").build()

    private fun textPart(text: String): String = """[{"type":"text","text":"$text"}]"""

    private fun previewPage(
        text: String,
        id: String = "msg_a",
        content: String = textPart(text),
    ): MockResponse = messagePage(assistantMsg(id = id, content = content), userMsg())

    private fun finalPage(text: String, extra: List<String> = emptyList()): MockResponse = messagePage(
        idleMsg(),
        assistantMsg(content = textPart(text), completed = true, finish = "stop"),
        *extra.toTypedArray(),
        userMsg(),
    )

    private fun installStreaming(
        event: () -> MockResponse,
        info: () -> MockResponse = { serverInfo() },
        usage: () -> MockResponse = { contextUsage() },
        preview: () -> MockResponse = { previewPage("Unused") },
        history: () -> MockResponse = { messagePage(userMsg()) },
        permission: () -> MockResponse = { json("""{"data":[]}""") },
        form: () -> MockResponse = { json("""{"data":[]}""") },
    ): RoutingDispatcher = install { request ->
        val path = request.url.encodedPath
        when {
            request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
            path == "/api/event" -> event()
            path == "/api/info" -> info()
            path == "/api/experimental/session/ses_1/context/usage" -> usage()
            path == "/api/session/ses_1/message" && request.url.queryParameter("limit") == "5" -> preview()
            path == "/api/session/ses_1/message" -> history()
            path == "/api/session/ses_1/permission" -> permission()
            path == "/api/session/ses_1/form" -> form()
            else -> json("{}", 404)
        }
    }

    private fun diagnosticsTiming(enabled: Boolean = true): TurnTiming =
        TurnTiming().also { it.beginDiagnostics(enabled) }

    private fun CoroutineScope.launchTurn(
        updates: CopyOnWriteArrayList<TurnUpdate>,
        streaming: Boolean = true,
        timing: TurnTiming = TurnTiming(),
        turnClient: OpenCodeClient = client(),
    ) = launch(Dispatchers.Default) {
        withTimeout(8_000) {
            turnClient.turn("ses_1", "msg_prompt_1", "hello", streaming, timing).collect { updates += it }
        }
    }

    private fun bodyText(request: RecordedRequest): String =
        String(request.body?.toByteArray() ?: ByteArray(0), Charsets.UTF_8)

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private suspend fun expectVoiceFailure(block: suspend () -> Unit): VoiceFailure {
        try {
            block()
        } catch (failure: VoiceFailure) {
            return failure
        }
        throw AssertionError("Expected VoiceFailure")
    }

    private fun sessionJson(
        id: String,
        title: String? = "Title",
        directory: String = "/work/project",
        projectId: String = "proj_1",
        parentId: String? = null,
        archived: Boolean = false,
    ): String = buildString {
        append("{")
        append("\"id\":\"").append(id).append("\",")
        append("\"projectID\":\"").append(projectId).append("\",")
        if (title != null) append("\"title\":\"").append(title).append("\",")
        append("\"time\":{\"created\":1,\"updated\":2")
        if (archived) append(",\"archived\":3")
        append("},")
        append("\"location\":{\"directory\":\"").append(directory).append("\"}")
        if (parentId != null) append(",\"parentID\":\"").append(parentId).append("\"")
        append("}")
    }

    private fun sessionState(id: String = "ses_1", busy: Long? = null, idle: Long? = null): MockResponse {
        val times = buildList {
            if (busy != null) add("\"busy\":$busy")
            if (idle != null) add("\"idle\":$idle")
        }.joinToString(",")
        return json("""{"data":{"id":"$id","time":{$times}}}""")
    }

    private fun assertReadOnlyGets(requests: List<RecordedRequest>) {
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.method == "GET" })
        assertTrue(requests.none {
            it.url.encodedPath.endsWith("/prompt") ||
                it.url.encodedPath.contains("interrupt") ||
                it.url.encodedPath.contains("inbox")
        })
    }

    @Test
    fun strictOriginAndCredentials() {
        expectIllegalArgument { OpenCodeClient("http://example.com", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient("https://user:pass@example.com", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient("https://example.com?x=1", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient("https://example.com#frag", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient("https://example.com/api", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient("https://example.com", "", "secret") }
        expectIllegalArgument { OpenCodeClient("https://example.com", "opencode", " ") }
        expectIllegalArgument { OpenCodeClient("https://example.com", "open:code", "secret") }
        expectIllegalArgument { OpenCodeClient.loopback("http://localhost:1234", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient.loopback("http://127.0.0.1:1234/path", "opencode", "secret") }
        expectIllegalArgument { OpenCodeClient.loopback("https://127.0.0.1:1234", "opencode", "secret") }

        val valid = OpenCodeClient("https://example.com/", "opencode", "secret")
        assertEquals("https://example.com/", valid.origin)
    }

    @Test
    fun pairIsAnonymousRawAndDoesNotFollowRedirects() = runBlocking {
        val redirect = AtomicBoolean(false)
        val dispatcher = install { request ->
            when {
                request.url.encodedPath == "/auth/connect/code-raw_123" && !redirect.get() -> json("""{"token":"paired-token"}""")
                else -> MockResponse.Builder().code(302).addHeader("Location", "/auth/connect/other").body("").build()
            }
        }
        val token = withTimeout(5_000) {
            OpenCodeClient.pairLoopback(origin(), "code-raw_123")
        }
        assertEquals("paired-token", token)
        val pairRequest = dispatcher.requests.single()
        assertEquals("GET", pairRequest.method)
        assertEquals("/auth/connect/code-raw_123", pairRequest.url.encodedPath)
        assertNull(pairRequest.url.query)
        assertNull(pairRequest.headers["Authorization"])
        assertEquals("application/json", pairRequest.headers["Accept"])

        redirect.set(true)
        val redirectFailure = expectVoiceFailure {
            OpenCodeClient.pairLoopback(origin(), "code-raw_123")
        }
        assertTrue(redirectFailure.message!!.contains("redirect"))
        assertEquals(2, dispatcher.requests.size)

        expectIllegalArgument { runBlocking { OpenCodeClient.pair("http://example.com", "code") } }
        expectIllegalArgument { runBlocking { OpenCodeClient.pairLoopback("http://localhost:1234", "code") } }
        expectIllegalArgument { runBlocking { OpenCodeClient.pairLoopback(origin(), "https://example.com/auth/connect/code") } }
    }

    @Test
    fun pairMapsServerErrorsToSanitizedFailures() = runBlocking {
        val dispatcher = install { json("""{"_tag":"UnauthorizedError","message":"secret pairing detail"}""", 401) }
        val failure = expectVoiceFailure {
            OpenCodeClient.pairLoopback(origin(), "bad-code")
        }
        assertTrue(failure.message!!.contains("Pairing code"))
        assertFalse(failure.message!!.contains("secret"))
        assertEquals(1, dispatcher.requests.size)
    }

    @Test
    fun testUsesUtf8BasicAuthAndValidatesV2Info() = runBlocking {
        val expectedAuth = "Basic " + Base64.getEncoder()
            .encodeToString("opencode:päss".toByteArray(Charsets.UTF_8))
        val dispatcher = install { request ->
            when (request.url.encodedPath) {
                "/api/info" -> json(
                    """{"version":"2.6.7","pid":42,"urls":["https://example.com"],"paths":{"tmp":"/tmp/opencode"}}""",
                )
                else -> json("""{"error":"unexpected"}""", 500)
            }
        }
        val value = withTimeout(5_000) { client("päss").test() }
        assertEquals("2.6.7", value)
        val request = dispatcher.requests.single()
        assertEquals("GET", request.method)
        assertEquals("application/json", request.headers["Accept"])
        assertEquals(expectedAuth, request.headers["Authorization"])

        install { json("""{"version":"2.6.7"}""") }
        val notV2 = expectVoiceFailure { client().test() }
        assertTrue(notV2.message!!.contains("unexpected response"))

        install { json("""{"hello":"world"}""") }
        assertTrue(expectVoiceFailure { client().test() }.message!!.contains("unexpected response"))

        install { json("""{"version":"1.2.3","pid":7,"urls":[],"paths":{"tmp":"/tmp"}}""") }
        assertTrue(expectVoiceFailure { client().test() }.message!!.contains("V2"))

        install { json("""{"_tag":"UnauthorizedError","message":"no"}""", 401) }
        val unauthorized = expectVoiceFailure { client().test() }
        assertFalse(unauthorized.message!!.contains("no"))
    }

    @Test
    fun sessionsPaginationAndFiltering() = runBlocking {
        val dispatcher = install { request ->
            when (request.url.queryParameter("cursor")) {
                null -> json(
                    """{"data":[
                        ${sessionJson("ses_root", title = "Root")},
                        ${sessionJson("ses_archived", archived = true)},
                        ${sessionJson("ses_child", parentId = "ses_root")},
                        ${sessionJson("ses_notitle", title = null, directory = "/other", projectId = "proj_2")}
                    ],"cursor":{"previous":null,"next":"cursor-2"}}""",
                )

                "cursor-2" -> json(
                    """{"data":[${sessionJson("ses_two", title = "Two")}],"cursor":{"previous":"cursor-1","next":"cursor-3"}}""",
                )

                else -> json("""{"data":[],"cursor":{"previous":null,"next":"cursor-4"}}""")
            }
        }
        val first = withTimeout(5_000) { client().sessions() }
        assertEquals(listOf("ses_root", "ses_notitle"), first.items.map { it.id })
        assertEquals("Root", first.items[0].title)
        assertEquals("/work/project", first.items[0].directory)
        assertEquals("proj_1", first.items[0].projectId)
        assertEquals("", first.items[1].title)
        assertEquals("cursor-2", first.next)

        val second = withTimeout(5_000) { client().sessions("cursor-2") }
        assertEquals(listOf("ses_two"), second.items.map { it.id })
        assertEquals("cursor-3", second.next)

        val third = withTimeout(5_000) { client().sessions("cursor-3") }
        assertTrue(third.items.isEmpty())
        assertNull(third.next)

        val firstRequest = dispatcher.requests[0]
        assertEquals("false", firstRequest.url.queryParameter("archived"))
        assertEquals("null", firstRequest.url.queryParameter("parentID"))
        assertEquals("desc", firstRequest.url.queryParameter("order"))
        assertEquals("50", firstRequest.url.queryParameter("limit"))
        val secondRequest = dispatcher.requests[1]
        assertEquals("cursor-2", secondRequest.url.queryParameter("cursor"))
        assertNull(secondRequest.url.queryParameter("order"))

        install { json("""{"data":[{"id":"ses_bad","projectID":"p"}],"cursor":{"next":null}}""") }
        assertTrue(expectVoiceFailure { client().sessions() }.message!!.contains("unexpected response"))
    }

    @Test
    fun checkRejectsBusyUsingBusyAndIdleTimestamps() = runBlocking {
        val time = AtomicReference("""{"created":1,"updated":2,"busy":100,"idle":200}""")
        install { request ->
            if (request.url.encodedPath == "/api/session/ses_1") {
                json(
                    """{"data":{"id":"ses_1","projectID":"p","time":${time.get()},"location":{"directory":"/work"}}}""",
                )
            } else {
                json("""{"_tag":"NotFoundError","message":"missing"}""", 404)
            }
        }
        withTimeout(5_000) { client().check("ses_1") }

        time.set("""{"created":1,"updated":2,"busy":300,"idle":200}""")
        val busy = expectVoiceFailure { client().check("ses_1") }
        assertTrue(busy.message!!.contains("busy"))

        time.set("""{"created":1,"updated":2,"busy":300}""")
        val busyNoIdle = expectVoiceFailure { client().check("ses_1") }
        assertTrue(busyNoIdle.message!!.contains("busy"))

        time.set("""{"created":1,"updated":2,"idle":200}""")
        withTimeout(5_000) { client().check("ses_1") }

        val notFound = expectVoiceFailure { client().check("ses_missing") }
        assertTrue(notFound.message!!.contains("not found"))
        assertFalse(notFound.message!!.contains("missing"))
    }

    @Test
    fun awaitInterruptionReadyBlocksOnBusyOrPendingUntilIdleAndReportsRequests() = runBlocking {
        val busy = AtomicBoolean(true)
        val permissionBody = AtomicReference(
            """{"data":[{"id":"perm_1","sessionID":"ses_1","action":"bash","resources":["ls"],"message":"Run?"}]}""",
        )
        val formBody = AtomicReference("""{"data":[]}""")
        val dispatcher = install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" ->
                    if (busy.get()) sessionState(busy = 300, idle = 200) else sessionState(busy = 200, idle = 300)
                "/api/session/ses_1/permission" -> json(permissionBody.get())
                "/api/session/ses_1/form" -> json(formBody.get())
                else -> json("{}", 404)
            }
        }
        val callbacks = CopyOnWriteArrayList<Request?>()
        val callbackThreads = CopyOnWriteArrayList<Thread>()
        val callerThread = Thread.currentThread()
        val job = launch {
            client().awaitInterruptionReady("ses_1") { request ->
                callbacks.add(request)
                callbackThreads.add(Thread.currentThread())
            }
        }
        waitUntil { callbacks.size == 1 }
        assertEquals("perm_1", callbacks[0]?.id)
        assertEquals(RequestKind.PERMISSION, callbacks[0]?.kind)

        permissionBody.set("""{"data":[]}""")
        formBody.set(
            """{"data":[{"id":"form_1","sessionID":"ses_1","title":"Question","fields":[{"key":"q","type":"string","title":"Q","description":"Answer?"}]}]}""",
        )
        busy.set(false)
        waitUntil { callbacks.size == 2 }
        assertEquals("form_1", callbacks[1]?.id)
        assertEquals(RequestKind.QUESTION, callbacks[1]?.kind)
        assertEquals("q", callbacks[1]?.fieldKey)
        assertFalse("Idle-with-pending must keep waiting.", job.isCompleted)

        formBody.set("""{"data":[]}""")
        waitUntil { callbacks.size == 3 }
        assertNull(callbacks[2])
        withTimeout(5_000) { job.join() }
        assertEquals(listOf("perm_1", "form_1", null), callbacks.map { it?.id })
        assertEquals(
            listOf("/api/session/ses_1/permission", "/api/session/ses_1/form", "/api/session/ses_1"),
            dispatcher.requests.take(3).map { it.url.encodedPath },
        )
        assertTrue(callbackThreads.isNotEmpty() && callbackThreads.all { it === callerThread })
        assertReadOnlyGets(dispatcher.requests)
    }

    @Test
    fun awaitInterruptionReadyUsesBoundedGetRetriesAndFailsClosed() = runBlocking {
        val sessionCalls = AtomicInteger()
        val retryDispatcher = install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> {
                    if (sessionCalls.incrementAndGet() <= 2) {
                        json("""{"error":"down"}""", 503)
                    } else {
                        sessionState(busy = 200, idle = 300)
                    }
                }
                "/api/session/ses_1/permission", "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        var waitingCallbacks = 0
        withTimeout(5_000) {
            client().awaitInterruptionReady("ses_1") { waitingCallbacks++ }
        }
        assertEquals(3, sessionCalls.get())
        assertEquals(0, waitingCallbacks)
        assertReadOnlyGets(retryDispatcher.requests)

        val authCalls = AtomicInteger()
        install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> {
                    authCalls.incrementAndGet()
                    json("""{"error":"unauthorized"}""", 401)
                }
                "/api/session/ses_1/permission", "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        val authFailure = expectVoiceFailure { client().awaitInterruptionReady("ses_1") {} }
        assertEquals("Authentication failed.", authFailure.message)
        assertEquals(1, authCalls.get())

        val redirectCalls = AtomicInteger()
        install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> {
                    redirectCalls.incrementAndGet()
                    redirect()
                }
                "/api/session/ses_1/permission", "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        val redirectFailure = expectVoiceFailure { client().awaitInterruptionReady("ses_1") {} }
        assertEquals("The server attempted a redirect.", redirectFailure.message)
        assertEquals(1, redirectCalls.get())

        val protocolCalls = AtomicInteger()
        install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> {
                    protocolCalls.incrementAndGet()
                    sessionState(id = "ses_other", busy = 300, idle = 200)
                }
                "/api/session/ses_1/permission", "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        val protocolFailure = expectVoiceFailure { client().awaitInterruptionReady("ses_1") {} }
        assertEquals("The server returned an unexpected response.", protocolFailure.message)
        assertEquals(1, protocolCalls.get())

        val permissionCalls = AtomicInteger()
        install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> sessionState(busy = 300, idle = 200)
                "/api/session/ses_1/permission" -> {
                    permissionCalls.incrementAndGet()
                    json("""{"data":"not-an-array"}""")
                }
                "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        var pendingCallbacks = 0
        val pendingFailure = expectVoiceFailure {
            client().awaitInterruptionReady("ses_1") { pendingCallbacks++ }
        }
        assertEquals("The server returned an unexpected response.", pendingFailure.message)
        assertEquals(1, permissionCalls.get())
        assertEquals(0, pendingCallbacks)

        val alwaysDown = AtomicInteger()
        val downDispatcher = install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> {
                    alwaysDown.incrementAndGet()
                    json("""{"error":"down"}""", 503)
                }
                "/api/session/ses_1/permission", "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        val downFailure = expectVoiceFailure {
            withTimeout(8_000) { client().awaitInterruptionReady("ses_1") {} }
        }
        assertTrue(downFailure.message!!.contains("temporarily unavailable"))
        assertEquals(5, alwaysDown.get())
        assertReadOnlyGets(downDispatcher.requests)
    }

    @Test
    fun awaitInterruptionReadyFailsClosedWhenEitherPendingListReturns404() = runBlocking {
        for (missingList in listOf("/api/session/ses_1/permission", "/api/session/ses_1/form")) {
            val dispatcher = install { request ->
                when (request.url.encodedPath) {
                    "/api/session/ses_1" -> sessionState(busy = 200, idle = 300)
                    "/api/session/ses_1/permission", "/api/session/ses_1/form" -> {
                        if (request.url.encodedPath == missingList) {
                            json("""{"_tag":"NotFoundError","message":"missing"}""", 404)
                        } else {
                            json("""{"data":[]}""")
                        }
                    }
                    else -> json("{}", 404)
                }
            }
            var callbacks = 0
            val failure = expectVoiceFailure {
                client().awaitInterruptionReady("ses_1") { callbacks++ }
            }
            assertEquals("Session not found.", failure.message)
            assertEquals(0, callbacks)
            assertReadOnlyGets(dispatcher.requests)
        }
    }

    @Test
    fun awaitInterruptionReadyIsCancellableAndIssuesOnlyReadOnlyGets() = runBlocking {
        val dispatcher = install { request ->
            when (request.url.encodedPath) {
                "/api/session/ses_1" -> sessionState(busy = 300, idle = 200)
                "/api/session/ses_1/permission" -> json(
                    """{"data":[{"id":"perm_1","sessionID":"ses_1","action":"bash","resources":["ls"]}]}""",
                )
                "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        val callbacks = CopyOnWriteArrayList<Request?>()
        val job = launch {
            client().awaitInterruptionReady("ses_1") { callbacks.add(it) }
        }
        waitUntil { callbacks.size == 1 }
        assertEquals("perm_1", callbacks.single()?.id)
        job.cancelAndJoin()
        val requestCount = dispatcher.requests.size
        delay(700)
        assertEquals(requestCount, dispatcher.requests.size)
        assertReadOnlyGets(dispatcher.requests)
    }

    @Test
    fun turnSubmitsOnceUsesHistoryAndIgnoresContentEvents() = runBlocking {
        val held = HeldSseBody()
        val messageCalls = AtomicInteger(0)
        val promptBodies = CopyOnWriteArrayList<String>()
        val dispatcher = install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> {
                    promptBodies += bodyText(request)
                    promptAck()
                }

                path == "/api/event" -> heldSse(held)

                path == "/api/session/ses_1/message" -> {
                    val call = messageCalls.incrementAndGet()
                    if (call == 1) {
                        json(
                            """{"data":[{"id":"msg_prompt_1","type":"user","text":"hello"}],"cursor":{"next":null}}""",
                        )
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[
                                    {"type":"reasoning","text":"hidden reasoning"},
                                    {"type":"tool","id":"t1","name":"bash","state":{"status":"completed","content":[{"type":"text","text":"raw tool output"}]}},
                                    {"type":"text","text":"Hello final."}
                                ]},
                                {"id":"msg_prompt_1","type":"user","text":"hello"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("""{"error":"unexpected"}""", 404)
            }
        }
        try {
            val updates = withTimeout(8_000) {
                client().turn("ses_1", "msg_prompt_1", "hello").toList()
            }
            assertEquals(1, promptBodies.size)
            assertEquals("""{"id":"msg_prompt_1","text":"hello"}""", promptBodies.single())
            val finished = updates.filterIsInstance<TurnUpdate.Finished>().single()
            assertEquals("Hello final.", finished.text)
            assertTrue(updates.first() is TurnUpdate.Waiting)
            val promptRequest = dispatcher.requests.single {
                it.method == "POST" && it.url.encodedPath == "/api/session/ses_1/prompt"
            }
            assertNull(promptRequest.url.query)
            val messageRequests = dispatcher.requests.filter { it.url.encodedPath == "/api/session/ses_1/message" }
            assertTrue(messageRequests.isNotEmpty())
            assertEquals("desc", messageRequests.first().url.queryParameter("order"))
        } finally {
            held.close()
        }
    }

    @Test
    fun turnWaitsForCompletionEventAndFilterBySession() = runBlocking {
        val eventPayload =
            """data: {"type":"session.text.delta","data":{"sessionID":"ses_1","delta":"WRONG"}}""" + "\n\n" +
                """data: {"type":"session.reasoning.delta","data":{"sessionID":"ses_1","delta":"hidden"}}""" + "\n\n" +
                """data: {"type":"session.tool.progress","data":{"sessionID":"ses_1","id":"t","metadata":{}}}""" + "\n\n" +
                """data: {"type":"session.execution.succeeded","data":{"sessionID":"ses_other"}}""" + "\n\n" +
                ": heartbeat\n\n"
        val held = HeldSseBody(eventPayload)
        val messageCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)

                path == "/api/session/ses_1/message" -> {
                    val call = messageCalls.incrementAndGet()
                    if (call == 1) {
                        json("""{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""")
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"From REST."}]},
                                {"id":"msg_prompt_1","type":"user"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val updates = withTimeout(8_000) {
                client().turn("ses_1", "msg_prompt_1", "hello").toList()
            }
            assertEquals("From REST.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertTrue(messageCalls.get() >= 2)
        } finally {
            held.close()
        }
    }

    @Test
    fun turnReconnectsAfterDisconnectWithoutResubmittingPrompt() = runBlocking {
        val eventCalls = AtomicInteger(0)
        val messageCalls = AtomicInteger(0)
        val promptCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> {
                    promptCalls.incrementAndGet()
                    promptAck()
                }

                path == "/api/event" -> {
                    if (eventCalls.incrementAndGet() == 1) {
                        json("""{"_tag":"ServiceUnavailable"}""", 503)
                    } else {
                        sse(
                            """{"type":"session.execution.succeeded","data":{"sessionID":"ses_1"}}""",
                            """{"type":"session.execution.succeeded","data":{"sessionID":"ses_1"}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/message" -> {
                    val call = messageCalls.incrementAndGet()
                    if (call <= 2 || eventCalls.get() < 2) {
                        json("""{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""")
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"Recovered."}]},
                                {"id":"msg_prompt_1","type":"user"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        val updates = withTimeout(8_000) {
            client().turn("ses_1", "msg_prompt_1", "hello").toList()
        }
        assertEquals(1, promptCalls.get())
        assertTrue(eventCalls.get() >= 2)
        assertTrue(updates.any { it is TurnUpdate.Reconnecting })
        assertEquals("Recovered.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
        assertEquals(1, updates.count { it is TurnUpdate.Finished })
    }

    @Test
    fun turnRecoversWhenCompletionEventIsMissed() = runBlocking {
        val held = HeldSseBody()
        val messageCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> {
                    if (messageCalls.incrementAndGet() == 1) {
                        json("""{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""")
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"Polled."}]},
                                {"id":"msg_prompt_1","type":"user"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val updates = withTimeout(8_000) {
                client().turn("ses_1", "msg_prompt_1", "hello").toList()
            }
            assertEquals("Polled.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertTrue(messageCalls.get() >= 2)
        } finally {
            held.close()
        }
    }

    @Test
    fun turnHandlesHistoryPaginationAnchorAndConcurrentInput() = runBlocking {
        val held = HeldSseBody()
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> {
                    if (request.url.queryParameter("cursor") == null) {
                        json(
                            """{"data":[
                                {"id":"msg_idle_later","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_later","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"Later."}]},
                                {"id":"msg_user_later","type":"user"}
                            ],"cursor":{"next":"older"}}""",
                        )
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_ours","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_ours","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"Ours."}]},
                                {"id":"msg_prompt_1","type":"user"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val updates = withTimeout(8_000) {
                client().turn("ses_1", "msg_prompt_1", "hello").toList()
            }
            assertEquals("Ours.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
        } finally {
            held.close()
        }

        val heldConcurrent = HeldSseBody()
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(heldConcurrent)
                path == "/api/session/ses_1/message" -> json(
                    """{"data":[
                        {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                        {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"Done."}]},
                        {"id":"msg_other_user","type":"user"},
                        {"id":"msg_prompt_1","type":"user"}
                    ],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val failure = expectVoiceFailure {
                withTimeout(8_000) {
                    client().turn("ses_1", "msg_prompt_1", "hello").toList()
                }
            }
            assertTrue(failure.message!!.contains("another message arrived"))
        } finally {
            heldConcurrent.close()
        }
    }

    @Test
    fun turnFailsClosedOnFailedIdleAndSanitizesError() = runBlocking {
        val held = HeldSseBody()
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> json(
                    """{"data":[
                        {"id":"msg_idle_1","type":"idle","outcome":"failed","error":{"type":"provider","message":"TOP SECRET PROVIDER BODY"}},
                        {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"partial"}]},
                        {"id":"msg_prompt_1","type":"user"}
                    ],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val failure = expectVoiceFailure {
                withTimeout(8_000) {
                    client().turn("ses_1", "msg_prompt_1", "hello").toList()
                }
            }
            assertFalse(failure.message!!.contains("TOP SECRET"))
            assertFalse(failure.message!!.contains("secret"))
        } finally {
            held.close()
        }
    }

    @Test
    fun permissionAttentionRepliesAndClearsWhenResolvedExternally() = runBlocking {
        val held = HeldSseBody()
        val resolved = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val replyCalls = CopyOnWriteArrayList<String>()
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> {
                    if (!finished.get()) {
                        json("""{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""")
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"After approval."}]},
                                {"id":"msg_prompt_1","type":"user"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> {
                    if (resolved.get()) {
                        json("""{"data":[]}""")
                    } else {
                        json(
                            """{"data":[{"id":"perm_1","sessionID":"ses_1","action":"bash","resources":["rm -rf /tmp/x"],"message":"Run command?"}]}""",
                        )
                    }
                }

                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                request.method == "POST" && path == "/api/session/ses_1/permission/perm_1/reply" -> {
                    replyCalls += bodyText(request)
                    MockResponse.Builder().code(204).body("").build()
                }

                else -> json("{}", 404)
            }
        }
        try {
            val updates = CopyOnWriteArrayList<TurnUpdate>()
            val job = launch(Dispatchers.Default) {
                withTimeout(8_000) {
                    client().turn("ses_1", "msg_prompt_1", "hello").collect { updates += it }
                }
            }
            waitUntil {
                updates.any { it is TurnUpdate.Attention }
            }
            val attention = updates.filterIsInstance<TurnUpdate.Attention>().first()
            assertEquals(RequestKind.PERMISSION, attention.request.kind)
            assertEquals("perm_1", attention.request.id)
            assertEquals("bash", attention.request.title)
            assertTrue(attention.request.detail.contains("rm -rf /tmp/x"))
            assertEquals(setOf("once", "reject"), attention.request.options.keys)
            assertEquals(0, replyCalls.size)

            withTimeout(5_000) {
                client().reply("ses_1", attention.request, "once")
            }
            assertEquals(1, replyCalls.size)
            assertEquals("""{"decision":"once"}""", replyCalls.single())

            val invalid = expectVoiceFailure {
                client().reply("ses_1", attention.request, "always")
            }
            assertTrue(invalid.message!!.contains("permission"))
            assertEquals(1, replyCalls.size)

            resolved.set(true)
            waitUntil { updates.count { it == TurnUpdate.Waiting } >= 2 }
            assertTrue(updates.last() == TurnUpdate.Waiting)
            finished.set(true)
            withTimeout(5_000) { job.join() }
            assertEquals("After approval.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
        } finally {
            held.close()
        }
    }

    @Test
    fun formQuestionAndUnknownFormSupportExplicitReplies() = runBlocking {
        val held = HeldSseBody()
        val mode = AtomicReference("question")
        val replyBodies = CopyOnWriteArrayList<String>()
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> json(
                    """{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> {
                    if (mode.get() == "question") {
                        json(
                            """{"data":[{"id":"form_1","sessionID":"ses_1","title":"Choose","fields":[
                                {"key":"answer","type":"string","title":"Answer","options":[
                                    {"value":"yes","label":"Yes"},{"value":"no","label":"No"}
                                ]}
                            ]}]}""",
                        )
                    } else {
                        json(
                            """{"data":[{"id":"form_2","sessionID":"ses_1","title":"External","fields":[
                                {"key":"code","type":"external","url":"https://example.com"}
                            ]}]}""",
                        )
                    }
                }

                request.method == "POST" && path == "/api/session/ses_1/form/form_1/reply" -> {
                    replyBodies += bodyText(request)
                    MockResponse.Builder().code(204).body("").build()
                }

                else -> json("{}", 404)
            }
        }
        try {
            val updates = CopyOnWriteArrayList<TurnUpdate>()
            val job = launch(Dispatchers.Default) {
                client().turn("ses_1", "msg_prompt_1", "hello").collect { updates += it }
            }
            waitUntil { updates.any { it is TurnUpdate.Attention } }
            val question = updates.filterIsInstance<TurnUpdate.Attention>().first().request
            assertEquals(RequestKind.QUESTION, question.kind)
            assertEquals("form_1", question.id)
            assertEquals("answer", question.fieldKey)
            assertEquals(mapOf("yes" to "Yes", "no" to "No"), question.options)
            assertFalse(question.custom)

            val invalid = expectVoiceFailure {
                client().reply("ses_1", question, "maybe")
            }
            assertTrue(invalid.message!!.contains("options"))
            assertTrue(replyBodies.isEmpty())

            withTimeout(5_000) {
                client().reply("ses_1", question, "yes")
            }
            assertEquals("""{"answer":{"answer":"yes"}}""", replyBodies.single())

            mode.set("external")
            job.cancelAndJoin()
            held.close()
            updates.clear()

            // A fresh turn shows the unknown form as EXTERNAL and refuses a voice answer.
            val held2 = HeldSseBody()
            install { request ->
                val path = request.url.encodedPath
                when {
                    request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                    path == "/api/event" -> heldSse(held2)
                    path == "/api/session/ses_1/message" -> json(
                        """{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""",
                    )

                    path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                    path == "/api/session/ses_1/form" -> json(
                        """{"data":[{"id":"form_2","sessionID":"ses_1","title":"External","fields":[
                            {"key":"code","type":"external","url":"https://example.com"}
                        ]}]}""",
                    )

                    else -> json("{}", 404)
                }
            }
            try {
                val externalUpdates = CopyOnWriteArrayList<TurnUpdate>()
                val externalJob = launch(Dispatchers.Default) {
                    client().turn("ses_1", "msg_prompt_1", "hello").collect { externalUpdates += it }
                }
                waitUntil { externalUpdates.any { it is TurnUpdate.Attention } }
                val external = externalUpdates.filterIsInstance<TurnUpdate.Attention>().first().request
                assertEquals(RequestKind.EXTERNAL, external.kind)
                assertEquals("form_2", external.id)
                val refused = expectVoiceFailure { client().reply("ses_1", external, "anything") }
                assertTrue(refused.message!!.contains("another OpenCode client"))
                externalJob.cancelAndJoin()
            } finally {
                held2.close()
            }
        } finally {
            held.close()
        }
    }

    @Test
    fun eventRoutingUsesFormSessionAndIgnoresOtherSessions() = runBlocking {
        val formResolved = AtomicBoolean(false)
        val formCalls = AtomicInteger(0)
        val eventBody = HeldSseBody(
            """data: {"type":"form.created","data":{"form":{"id":"form_x","sessionID":"ses_other","title":"Other","fields":[{"key":"k","type":"external","url":"x"}]}}}""" + "\n\n",
        )
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(eventBody)

                path == "/api/session/ses_1/message" -> json(
                    """{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> {
                    val call = formCalls.incrementAndGet()
                    if (!formResolved.get()) {
                        json(
                            """{"data":[{"id":"form_x","sessionID":"ses_1","title":"Other","fields":[{"key":"k","type":"external","url":"x"}]}]}""",
                        )
                    } else {
                        json("""{"data":[]}""")
                    }
                }

                else -> json("{}", 404)
            }
        }
        try {
            val updates = CopyOnWriteArrayList<TurnUpdate>()
            val job = launch(Dispatchers.Default) {
                client().turn("ses_1", "msg_prompt_1", "hello").collect { updates += it }
            }
            waitUntil { updates.any { it is TurnUpdate.Attention } }
            val request = updates.filterIsInstance<TurnUpdate.Attention>().first().request
            assertEquals("form_x", request.id)
            assertEquals(RequestKind.EXTERNAL, request.kind)
            assertTrue(formCalls.get() >= 1)

            // The turn stays attentive until the form is resolved elsewhere.
            formResolved.set(true)
            waitUntil { updates.count { it is TurnUpdate.Waiting } >= 2 }
            assertTrue(updates.last() is TurnUpdate.Waiting)
            assertEquals(1, updates.filterIsInstance<TurnUpdate.Attention>().size)
            job.cancelAndJoin()
        } finally {
            eventBody.close()
        }
    }

    @Test
    fun oversizedAndMalformedResponsesFailSanitized() = runBlocking {
        install {
            MockResponse.Builder()
                .code(200)
                .body("x".repeat((MAX_RESPONSE_BYTES + 1).toInt()))
                .build()
        }
        val tooLarge = expectVoiceFailure { client().test() }
        assertTrue(tooLarge.message!!.contains("too large"))

        install { json("""{"secret":"TOP SECRET","bad":""") }
        val malformed = expectVoiceFailure { client().test() }
        assertTrue(malformed.message!!.contains("unexpected response"))
        assertFalse(malformed.message!!.contains("TOP SECRET"))

        install { json("""{"data":[]}""", 500) }
        val serverError = expectVoiceFailure { client().sessions() }
        assertTrue(serverError.message!!.contains("HTTP 500"))
        assertFalse(serverError.message!!.contains("data"))
    }

    @Test
    fun cancellingTurnCancelsStreamingCalls() = runBlocking {
        val held = HeldSseBody()
        val started = CountDownLatch(1)
        install { request ->
            when {
                request.method == "POST" && request.url.encodedPath == "/api/session/ses_1/prompt" -> promptAck()
                request.url.encodedPath == "/api/event" -> {
                    started.countDown()
                    heldSse(held)
                }

                request.url.encodedPath == "/api/session/ses_1/message" -> json(
                    """{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""",
                )

                request.url.encodedPath == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                request.url.encodedPath == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val job = launch(Dispatchers.Default) {
                withTimeout(5_000) {
                    client().turn("ses_1", "msg_prompt_1", "hello").collect { }
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
        } finally {
            held.close()
        }
    }


    @Test
    fun retryAfterZeroIsNotRetriedForPairOrPrompt() = runBlocking {
        val pairCalls = AtomicInteger(0)
        val promptCalls = AtomicInteger(0)
        val pair408Calls = AtomicInteger(0)
        install { request ->
            when {
                request.url.encodedPath == "/auth/connect/code-503" -> {
                    pairCalls.incrementAndGet()
                    MockResponse.Builder()
                        .code(503)
                        .addHeader("Retry-After", "0")
                        .body("busy")
                        .build()
                }

                request.url.encodedPath == "/auth/connect/code-408" -> {
                    pair408Calls.incrementAndGet()
                    MockResponse.Builder().code(408).body("timeout").build()
                }

                request.method == "POST" && request.url.encodedPath == "/api/session/ses_1/prompt" -> {
                    promptCalls.incrementAndGet()
                    MockResponse.Builder()
                        .code(503)
                        .addHeader("Retry-After", "0")
                        .body("busy")
                        .build()
                }

                else -> json("{}", 404)
            }
        }
        expectVoiceFailure { withTimeout(5_000) { OpenCodeClient.pairLoopback(origin(), "code-503") } }
        assertEquals(1, pairCalls.get())
        expectVoiceFailure { withTimeout(5_000) { OpenCodeClient.pairLoopback(origin(), "code-408") } }
        assertEquals(1, pair408Calls.get())
        val promptFailure = expectVoiceFailure {
            withTimeout(5_000) { client().turn("ses_1", "msg_prompt_1", "hello").collect { } }
        }
        assertTrue(promptFailure.message!!.contains("not be retried"))
        assertEquals(1, promptCalls.get())
    }

    @Test
    fun promptAckMustMatchSentPromptAndIsNeverRetried() = runBlocking {
        val posts = AtomicInteger(0)
        install { request ->
            if (request.method == "POST" && request.url.encodedPath == "/api/session/ses_1/prompt") {
                posts.incrementAndGet()
                json("""{"data":{"id":"msg_other","sessionID":"ses_1","type":"user"}}""")
            } else {
                json("{}", 404)
            }
        }
        val failure = expectVoiceFailure {
            withTimeout(5_000) { client().turn("ses_1", "msg_prompt_1", "hello").collect { } }
        }
        assertTrue(failure.message!!.contains("not be retried"))
        assertEquals(1, posts.get())
    }

    @Test
    fun restTransientFailureReconnectsAndReconcilesWithoutReplayingPrompt() = runBlocking {
        val held = HeldSseBody()
        val promptCalls = AtomicInteger(0)
        val messageCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> {
                    promptCalls.incrementAndGet()
                    promptAck()
                }

                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> {
                    if (messageCalls.incrementAndGet() == 1) {
                        json("""{"error":"down"}""", 503)
                    } else {
                        json(
                            """{"data":[
                                {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                                {"id":"msg_assistant_1","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","content":[{"type":"text","text":"After retry."}]},
                                {"id":"msg_prompt_1","type":"user"}
                            ],"cursor":{"next":null}}""",
                        )
                    }
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val updates = withTimeout(8_000) {
                client().turn("ses_1", "msg_prompt_1", "hello").toList()
            }
            assertTrue(updates.any { it is TurnUpdate.Reconnecting })
            assertEquals("After retry.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertEquals(1, promptCalls.get())
            assertTrue(messageCalls.get() >= 2)
        } finally {
            held.close()
        }
    }

    @Test
    fun eventStreamUsesTerminalTypesAndIgnoresDeltas() = runBlocking {
        val eventBody = HeldSseBody(
            """data: {"type":"session.text.delta","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","ordinal":0,"delta":"wrong"}}""" + "\n\n" +
                """data: {"type":"session.reasoning.delta","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","ordinal":0,"delta":"hidden"}}""" + "\n\n" +
                """data: {"type":"session.tool.progress","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","id":"t","metadata":{}}}""" + "\n\n",
        )
        val eventRequest = AtomicReference<RecordedRequest?>()
        val messageCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> {
                    eventRequest.set(request)
                    heldSse(eventBody)
                }

                path == "/api/session/ses_1/message" -> {
                    messageCalls.incrementAndGet()
                    json("""{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""")
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val job = launch(Dispatchers.Default) {
                client().turn("ses_1", "msg_prompt_1", "hello").collect { }
            }
            waitUntil { eventRequest.get() != null && messageCalls.get() >= 2 }
            val callsAfterConnect = messageCalls.get()
            kotlinx.coroutines.delay(400)
            assertEquals(callsAfterConnect, messageCalls.get())
            val types = eventRequest.get()!!.url.queryParameterValues("types").filterNotNull()
            assertTrue(types.contains("session.execution.succeeded"))
            assertTrue(types.contains("session.execution.failed"))
            assertTrue(types.contains("permission.asked"))
            assertTrue(types.contains("form.created"))
            assertFalse(types.contains("session.text.delta"))
            job.cancelAndJoin()
        } finally {
            eventBody.close()
        }
    }

    @Test
    fun currentRequestRestoredAfterReconnect() = runBlocking {
        val first = HeldSseBody()
        val second = HeldSseBody()
        val sseCalls = AtomicInteger(0)
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> {
                    if (sseCalls.incrementAndGet() == 1) heldSse(first) else heldSse(second)
                }

                path == "/api/session/ses_1/message" -> json(
                    """{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> json(
                    """{"data":[{"id":"perm_1","sessionID":"ses_1","action":"bash","resources":["ls"]}]}""",
                )

                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val job = launch(Dispatchers.Default) {
                client().turn("ses_1", "msg_prompt_1", "hello").collect { updates += it }
            }
            waitUntil { updates.any { it is TurnUpdate.Attention } }
            first.close()
            waitUntil {
                updates.any { it is TurnUpdate.Reconnecting } &&
                    sseCalls.get() >= 2 &&
                    updates.count { it is TurnUpdate.Attention } >= 2
            }
            job.cancelAndJoin()
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun persistentPermissionFailureIsBoundedAndDoesNotReplayPrompt() = runBlocking {
        val held = HeldSseBody()
        val promptCalls = AtomicInteger(0)
        val permissionCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> {
                    promptCalls.incrementAndGet()
                    promptAck()
                }

                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> json(
                    """{"data":[{"id":"msg_prompt_1","type":"user"}],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> {
                    permissionCalls.incrementAndGet()
                    json("""{"error":"down"}""", 503)
                }

                else -> json("{}", 404)
            }
        }
        try {
            val failure = expectVoiceFailure {
                withTimeout(8_000) {
                    client().turn("ses_1", "msg_prompt_1", "hello").collect { }
                }
            }
            assertTrue(failure.message!!.contains("temporarily unavailable"))
            assertEquals(1, promptCalls.get())
            assertEquals(5, permissionCalls.get())
        } finally {
            held.close()
        }
    }

    @Test
    fun assistantToolCallsAndErroredAssistantAreNotFinalText() = runBlocking {
        val held = HeldSseBody()
        val promptCalls = AtomicInteger(0)
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> {
                    promptCalls.incrementAndGet()
                    promptAck()
                }

                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> json(
                    """{"data":[
                        {"id":"msg_idle_1","type":"idle","outcome":"succeeded"},
                        {"id":"msg_assistant_tool_complete","type":"assistant","time":{"created":1,"completed":2},"finish":"tool-calls","content":[{"type":"text","text":"Intermediate tool text."}]},
                        {"id":"msg_assistant_tool_missing_time","type":"assistant","time":{"created":1},"finish":"tool-calls","content":[{"type":"text","text":"Incomplete tool text."}]},
                        {"id":"msg_assistant_error","type":"assistant","time":{"created":1,"completed":2},"finish":"stop","error":{"type":"provider","message":"secret"},"content":[{"type":"text","text":"Errored text."}]},
                        {"id":"msg_prompt_1","type":"user"}
                    ],"cursor":{"next":null}}""",
                )

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val failure = expectVoiceFailure {
                withTimeout(8_000) {
                    client().turn("ses_1", "msg_prompt_1", "hello").collect { }
                }
            }
            assertTrue(failure.message!!.contains("without a final response"))
            assertFalse(failure.message!!.contains("secret"))
            assertEquals(1, promptCalls.get())
        } finally {
            held.close()
        }
    }

    @Test
    fun streamingPreviewUsesConfirmedSnapshotsAndTiming() = runBlocking {
        val frames = listOf(
            """{"type":"session.text.delta","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","ordinal":0,"delta":"WRONG"}}""",
            """{"type":"session.text.delta","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","ordinal":0,"delta":"WRONG"}}""",
            """{"type":"session.text.delta","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","ordinal":1,"delta":"WRONG-2"}}""",
            """{"type":"session.text.delta","data":{"sessionID":"ses_other","assistantMessageID":"msg_b","ordinal":0,"delta":"UNRELATED"}}""",
            """{"type":"session.reasoning.delta","data":{"sessionID":"ses_1","delta":"hidden-reasoning"}}""",
            """{"type":"session.text.started","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","ordinal":0}}""",
            """{"type":"session.tool.progress","data":{"sessionID":"ses_1","assistantMessageID":"msg_a","id":"t","metadata":{}}}""",
            """{"type":"session.execution.succeeded","data":{"sessionID":"ses_other"}}""",
            """{"type":"session.execution.succeeded","data":{"sessionID":"ses_other"}}""",
        )
        val held = HeldSseBody(frames.joinToString("") { "data: $it\n\n" })
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val previewCalls = AtomicInteger(0)
        val timing = diagnosticsTiming()
        val dispatcher = installStreaming(
            event = { heldSse(held) },
            history = { if (finalReady.get()) finalPage("Hello world") else messagePage(userMsg()) },
            preview = {
                when (previewCalls.incrementAndGet()) {
                    1 -> previewPage(
                        "Hel",
                        content = """[{"type":"reasoning","text":"hidden"},{"type":"text","text":"Hel"}]""",
                    )
                    2 -> previewPage("Hello")
                    else -> previewPage("Hello world")
                }
            },
        )
        try {
            val job = launchTurn(updates, timing = timing)
            waitUntil { updates.any { it is TurnUpdate.Preview && it.text == "Hello world" } }
            assertTrue(timing.diagnostics.value?.enabled == true)
            assertTrue(timing.diagnostics.value?.incrementalText == true)
            assertFalse(timing.diagnostics.value?.toolExecution == true)
            assertNull(timing.diagnostics.value?.reason)
            finalReady.set(true)
            held.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            val previews = updates.filterIsInstance<TurnUpdate.Preview>().map { it.text }
            assertEquals(listOf("Hel", "Hello", "Hello world"), previews.distinct())
            assertFalse(previews.any {
                it.contains("hidden") || it.contains("WRONG") || it.contains("UNRELATED")
            })
            assertEquals("Hello world", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertEquals(1, updates.count { it is TurnUpdate.Finished })
            assertTrue(updates.none { it is TurnUpdate.Invalidated })
            assertTrue(updates.first() is TurnUpdate.Waiting)
            assertEquals(
                1,
                dispatcher.requests.count {
                    it.method == "POST" && it.url.encodedPath == "/api/session/ses_1/prompt"
                },
            )

            val usage = dispatcher.requests.single { it.url.encodedPath.contains("context/usage") }
            assertEquals("1", usage.url.queryParameter("topItems"))
            assertEquals("false", usage.url.queryParameter("includeText"))
            assertEquals(1, dispatcher.requests.count { it.url.encodedPath == "/api/info" })
            val previewReqs = dispatcher.requests.filter {
                it.url.encodedPath == "/api/session/ses_1/message" && it.url.queryParameter("limit") == "5"
            }
            assertTrue(previewReqs.size >= 4 && previewReqs.all { it.url.queryParameter("order") == "desc" })
            val historyReqs = dispatcher.requests.filter {
                it.url.encodedPath == "/api/session/ses_1/message" && it.url.queryParameter("limit") == "40"
            }
            assertTrue(historyReqs.isNotEmpty())
            assertTrue(dispatcher.requests.count { it.url.encodedPath == "/api/session/ses_1/permission" } <= 2)
            assertTrue(dispatcher.requests.count { it.url.encodedPath == "/api/session/ses_1/form" } <= 2)
            val types = dispatcher.requests.first { it.url.encodedPath == "/api/event" }
                .url.queryParameterValues("types").filterNotNull()
            assertFalse(types.contains("session.text.delta") || types.contains("session.text.started"))

            val submit = timing[TurnTiming.Point.SUBMIT]
            val first = timing[TurnTiming.Point.FIRST_TEXT]
            val fin = timing[TurnTiming.Point.FINAL]
            assertTrue(submit != null && first != null && fin != null)
            assertTrue(submit!! <= first!! && first <= fin!!)
        } finally {
            held.close()
        }
    }

    @Test
    fun initialPendingPermissionBlocksPreviewUntilDelayedCheck() = runBlocking {
        val held = HeldSseBody()
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val pendingMode = AtomicBoolean(true)
        val permissionRelease = CountDownLatch(1)
        val previewCalls = AtomicInteger(0)
        val usageCalls = AtomicInteger(0)
        val dispatcher = installStreaming(
            event = { heldSse(held) },
            usage = { usageCalls.incrementAndGet(); contextUsage() },
            preview = { previewCalls.incrementAndGet(); previewPage("NOPE") },
            history = { if (finalReady.get()) finalPage("Fallback.") else messagePage(userMsg()) },
            permission = {
                if (pendingMode.get()) {
                    permissionRelease.await(5, TimeUnit.SECONDS)
                    json(
                        """{"data":[{"id":"perm_1","sessionID":"ses_1","action":"bash","resources":["ls"],"message":"Run?"}]}""",
                    )
                } else {
                    json("""{"data":[]}""")
                }
            },
        )
        try {
            val job = launchTurn(updates)
            waitUntil { usageCalls.get() == 1 }
            delay(450)
            assertEquals(0, previewCalls.get())
            assertTrue(updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })

            pendingMode.set(false)
            permissionRelease.countDown()
            waitUntil { updates.any { it is TurnUpdate.Attention } }
            assertEquals("perm_1", updates.filterIsInstance<TurnUpdate.Attention>().single().request.id)
            assertTrue(updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })

            finalReady.set(true)
            held.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            assertEquals("Fallback.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertTrue(updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })
            assertEquals(0, previewCalls.get())
            assertEquals(1, dispatcher.requests.count { it.url.encodedPath.contains("context/usage") })
        } finally {
            permissionRelease.countDown()
            held.close()
        }
    }

    @Test
    fun pendingPermissionAfterPreviewInvalidatesBeforeAttentionAndStopsSampling() = runBlocking {
        val first = HeldSseBody(
            trailer = """data: {"type":"session.execution.succeeded","data":{"sessionID":"ses_1"}}""" + "\n\n",
        )
        val second = HeldSseBody()
        val sseCalls = AtomicInteger(0)
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val pendingMode = AtomicBoolean(false)
        val timing = diagnosticsTiming()
        installStreaming(
            event = { if (sseCalls.incrementAndGet() == 1) heldSse(first) else heldSse(second) },
            preview = { previewPage("Hello") },
            history = { if (finalReady.get()) finalPage("Done.") else messagePage(userMsg()) },
            permission = {
                if (pendingMode.get()) {
                    json(
                        """{"data":[{"id":"perm_1","sessionID":"ses_1","action":"bash","resources":["ls"],"message":"Run?"}]}""",
                    )
                } else {
                    json("""{"data":[]}""")
                }
            },
        )
        try {
            val job = launchTurn(updates, timing = timing)
            waitUntil { updates.any { it is TurnUpdate.Preview && it.text == "Hello" } }
            pendingMode.set(true)
            first.close()
            waitUntil { updates.any { it is TurnUpdate.Attention } }

            val invalidatedIndex = updates.indexOfFirst { it is TurnUpdate.Invalidated }
            val attentionIndex = updates.indexOfFirst { it is TurnUpdate.Attention }
            assertTrue(invalidatedIndex >= 0 && attentionIndex > invalidatedIndex)
            assertEquals(PlaybackReason.PENDING_REQUEST, timing.diagnostics.value?.reason)
            assertTrue(updates.take(invalidatedIndex).any { it is TurnUpdate.Preview && it.text == "Hello" })
            assertTrue(updates.drop(invalidatedIndex + 1).none { it is TurnUpdate.Preview })
            assertEquals("perm_1", updates.filterIsInstance<TurnUpdate.Attention>().single().request.id)

            finalReady.set(true)
            second.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            assertEquals("Done.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertEquals(1, updates.count { it is TurnUpdate.Invalidated })
            assertEquals(1, updates.count { it is TurnUpdate.Finished })
            assertEquals(PlaybackReason.PENDING_REQUEST, timing.diagnostics.value?.reason)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun streamingGateFallsBackForUnsupportedMalformedOrToolEnabledSessions() = runBlocking {
        val cases = listOf(
            GateCase("unsupported version", { serverInfo("2.6.6") }, null, false),
            GateCase("v1 server", { json("""{"version":"1.2.3","pid":1,"urls":[],"paths":{"tmp":"/tmp"}}""") }, null, false),
            GateCase("malformed info", { json("""{"version":""") }, null, false),
            GateCase("info unavailable", { json("""{"error":"down"}""", 503) }, null, false),
            GateCase("estimated source", { serverInfo() }, { contextUsage(source = "estimated") }, true),
            GateCase(
                "tools present",
                { serverInfo() },
                { contextUsage(tools = """[{"label":"bash","source":"tools","chars":1,"tokens":1}]""") },
                true,
            ),
            GateCase("wrong session", { serverInfo() }, { contextUsage(sessionId = "ses_other") }, true),
            GateCase("missing tools", { serverInfo() }, { json("""{"data":{"sessionID":"ses_1","prompt":{"source":"live"}}}""") }, true),
            GateCase("malformed usage", { serverInfo() }, { json("""{"data":{"sessionID":""") }, true),
            GateCase("usage missing", { serverInfo() }, { json("""{"_tag":"NotFoundError"}""", 404) }, true),
        )
        for (case in cases) {
            val held = HeldSseBody()
            val updates = CopyOnWriteArrayList<TurnUpdate>()
            val finalReady = AtomicBoolean(false)
            val infoCalls = AtomicInteger(0)
            val contextCalls = AtomicInteger(0)
            val previewCalls = AtomicInteger(0)
            installStreaming(
                event = { heldSse(held) },
                info = { infoCalls.incrementAndGet(); case.info() },
                usage = { contextCalls.incrementAndGet(); case.usage?.invoke() ?: json("{}", 404) },
                preview = { previewCalls.incrementAndGet(); previewPage("LEAK") },
                history = { if (finalReady.get()) finalPage("Fallback.") else messagePage(userMsg()) },
            )
            try {
                val job = launchTurn(updates)
                waitUntil { if (case.expectContext) contextCalls.get() > 0 else infoCalls.get() > 0 }
                delay(120)
                assertEquals(case.label, 1, infoCalls.get())
                assertEquals(case.label, if (case.expectContext) 1 else 0, contextCalls.get())
                assertEquals(case.label, 0, previewCalls.get())
                assertTrue(case.label, updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })
                finalReady.set(true)
                held.close()
                waitUntil { updates.any { it is TurnUpdate.Finished } }
                withTimeout(5_000) { job.join() }
                assertEquals(case.label, "Fallback.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
                assertTrue(case.label, updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })
                assertEquals(case.label, 0, previewCalls.get())
            } finally {
                held.close()
            }
        }
    }

    @Test
    fun streamingProbeAndPreviewFailSecureOnAuthAndRedirects() = runBlocking {
        suspend fun runCase(label: String, expected: String, info: MockResponse?, usage: MockResponse?, preview: MockResponse?) {
            val held = HeldSseBody()
            val previewCalls = AtomicInteger(0)
            installStreaming(
                event = { heldSse(held) },
                info = { info ?: serverInfo() },
                usage = { usage ?: contextUsage() },
                preview = { previewCalls.incrementAndGet(); preview ?: previewPage("Hi") },
                history = { messagePage(userMsg()) },
            )
            try {
                val failure = expectVoiceFailure {
                    withTimeout(5_000) {
                        client().turn("ses_1", "msg_prompt_1", "hello", streaming = true, timing = TurnTiming()).toList()
                    }
                }
                assertTrue(label, failure.message!!.contains(expected))
                if (preview != null) assertTrue(label, previewCalls.get() >= 1)
            } finally {
                held.close()
            }
        }
        runCase("info auth", "Authentication failed", json("""{"_tag":"UnauthorizedError"}""", 401), null, null)
        runCase("info redirect", "redirect", redirect(), null, null)
        runCase("usage auth", "Authentication failed", null, json("""{"_tag":"UnauthorizedError"}""", 401), null)
        runCase("usage redirect", "redirect", null, redirect(), null)
        runCase("preview auth", "Authentication failed", null, null, json("""{"_tag":"UnauthorizedError"}""", 401))
    }

    @Test
    fun durableFinalReconcilesTailCorrectionAndInvalidatesStructuralChanges() = runBlocking {
        val toolContent = """[{"type":"tool","id":"t","name":"bash","state":{"status":"running","input":{},"metadata":{}}},{"type":"text","text":"Done."}]"""
        val cases = listOf(
            FinalCase("tail correction", { finalPage("Ready. Corrected answer.") }, "Ready. Corrected answer.", false),
            FinalCase(
                "replaced assistant",
                {
                    messagePage(
                        idleMsg(),
                        assistantMsg(id = "msg_b", content = textPart("Ready. Corrected answer."), completed = true, finish = "stop"),
                        userMsg(),
                    )
                },
                "Ready. Corrected answer.",
                true,
            ),
            FinalCase(
                "multiple assistants",
                {
                    messagePage(
                        idleMsg(),
                        assistantMsg(id = "msg_b", content = textPart("Done."), completed = true, finish = "stop"),
                        assistantMsg(id = "msg_a", content = textPart("Ready. Draft"), completed = true, finish = "stop"),
                        userMsg(),
                    )
                },
                "Done.",
                true,
            ),
            FinalCase(
                "tool content",
                {
                    messagePage(
                        idleMsg(),
                        assistantMsg(id = "msg_a", content = toolContent, completed = true, finish = "stop"),
                        userMsg(),
                    )
                },
                "Done.",
                true,
            ),
            FinalCase(
                "retry content",
                {
                    messagePage(
                        idleMsg(),
                        assistantMsg(
                            id = "msg_a",
                            content = textPart("Done."),
                            completed = true,
                            finish = "stop",
                            extra = "\"retry\":{\"attempt\":1,\"at\":2}",
                        ),
                        userMsg(),
                    )
                },
                "Done.",
                true,
            ),
            FinalCase(
                "other ambiguity",
                {
                    messagePage(
                        idleMsg(),
                        assistantMsg(id = "msg_a", content = textPart("Done."), completed = true, finish = "stop"),
                        """{"id":"msg_c","type":"compaction","status":"running"}""",
                        userMsg(),
                    )
                },
                "Done.",
                true,
            ),
        )
        for (case in cases) {
            val held = HeldSseBody()
            val updates = CopyOnWriteArrayList<TurnUpdate>()
            val finalReady = AtomicBoolean(false)
            installStreaming(
                event = { heldSse(held) },
                preview = { previewPage("Ready. Draft") },
                history = { if (finalReady.get()) case.history() else messagePage(userMsg()) },
            )
            try {
                val job = launchTurn(updates)
                waitUntil { updates.any { it is TurnUpdate.Preview && it.text == "Ready. Draft" } }
                finalReady.set(true)
                held.close()
                waitUntil { updates.any { it is TurnUpdate.Finished } }
                withTimeout(5_000) { job.join() }
                assertEquals(case.label, case.finalText, updates.filterIsInstance<TurnUpdate.Finished>().single().text)
                assertEquals(case.label, 1, updates.count { it is TurnUpdate.Finished })
                val invalidatedIndex = updates.indexOfFirst { it is TurnUpdate.Invalidated }
                if (case.invalidates) {
                    val previewIndex = updates.indexOfFirst { it is TurnUpdate.Preview && it.text == "Ready. Draft" }
                    val finishedIndex = updates.indexOfFirst { it is TurnUpdate.Finished }
                    assertTrue(case.label, invalidatedIndex > previewIndex && invalidatedIndex < finishedIndex)
                    assertEquals(case.label, 1, updates.count { it is TurnUpdate.Invalidated })
                } else {
                    assertTrue(case.label, invalidatedIndex < 0)
                }
            } finally {
                held.close()
            }
        }
    }

    @Test
    fun streamingToolSnapshotInvalidatesPreviewBeforeSettlement() = runBlocking {
        val held = HeldSseBody()
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val previewCalls = AtomicInteger(0)
        val toolContent = """[{"type":"text","text":"Let me check."},{"type":"tool","id":"t1","name":"bash","state":{"status":"running","input":{},"metadata":{}}}]"""
        val timing = diagnosticsTiming()
        installStreaming(
            event = { heldSse(held) },
            preview = {
                if (previewCalls.incrementAndGet() <= 2) previewPage("Let me check.")
                else previewPage("Let me check.", content = toolContent)
            },
            history = {
                if (finalReady.get()) {
                    finalPage(
                        "Done.",
                        listOf(assistantMsg(content = textPart("Let me check."), completed = true, finish = "tool-calls")),
                    )
                } else {
                    messagePage(userMsg())
                }
            },
        )
        try {
            val job = launchTurn(updates, timing = timing)
            waitUntil { updates.any { it is TurnUpdate.Invalidated } }
            val invalidatedIndex = updates.indexOfFirst { it is TurnUpdate.Invalidated }
            assertTrue(updates.take(invalidatedIndex).any { it is TurnUpdate.Preview && it.text == "Let me check." })
            assertTrue(updates.drop(invalidatedIndex).none { it is TurnUpdate.Preview })
            assertEquals(PlaybackReason.AMBIGUOUS, timing.diagnostics.value?.reason)
            assertTrue(timing.diagnostics.value?.toolExecution == true)
            finalReady.set(true)
            held.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            assertEquals("Done.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertEquals(1, updates.count { it is TurnUpdate.Invalidated })
            assertEquals(1, updates.count { it is TurnUpdate.Finished })
            assertEquals(PlaybackReason.AMBIGUOUS, timing.diagnostics.value?.reason)
            assertTrue(timing.diagnostics.value?.toolExecution == true)
        } finally {
            held.close()
        }
    }

    @Test
    fun streamingReconnectFallsBackToSettlementWithoutInvalidatingCompatiblePreview() = runBlocking {
        val first = HeldSseBody()
        val second = HeldSseBody()
        val sseCalls = AtomicInteger(0)
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val previewCalls = AtomicInteger(0)
        val timing = diagnosticsTiming()
        installStreaming(
            event = { if (sseCalls.incrementAndGet() == 1) heldSse(first) else heldSse(second) },
            preview = { previewCalls.incrementAndGet(); previewPage("Partial") },
            history = { if (finalReady.get()) finalPage("Partial final.") else messagePage(userMsg()) },
        )
        try {
            val job = launchTurn(updates, timing = timing)
            waitUntil { updates.any { it is TurnUpdate.Preview && it.text == "Partial" } }
            first.close()
            waitUntil { updates.any { it is TurnUpdate.Reconnecting } }
            assertEquals(PlaybackReason.RECONNECT, timing.diagnostics.value?.reason)
            val callsAfterReconnect = previewCalls.get()
            delay(450)
            assertEquals(callsAfterReconnect, previewCalls.get())
            assertTrue(updates.none { it is TurnUpdate.Invalidated })

            finalReady.set(true)
            second.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            assertEquals("Partial final.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertEquals(1, updates.count { it is TurnUpdate.Finished })
            assertTrue(updates.none { it is TurnUpdate.Invalidated })
            assertEquals(PlaybackReason.RECONNECT, timing.diagnostics.value?.reason)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun streamingShortAnswerIsNotDelayedByHangingProbe() = runBlocking {
        val release = CountDownLatch(1)
        val held = HeldSseBody()
        val previewCalls = AtomicInteger(0)
        val heldUsage = HeldJsonBody(
            release,
            """{"data":{"sessionID":"ses_1","prompt":{"source":"live","tools":[]}}}""",
        )
        installStreaming(
            event = { heldSse(held) },
            usage = {
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(heldUsage)
                    .build()
            },
            preview = { previewCalls.incrementAndGet(); previewPage("NOPE") },
            history = { finalPage("Fast.") },
        )
        try {
            val started = System.nanoTime()
            val updates = withTimeout(3_000) {
                client().turn("ses_1", "msg_prompt_1", "hello", streaming = true, timing = TurnTiming()).toList()
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals("Fast.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertTrue(updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })
            assertTrue("elapsed=$elapsedMs", elapsedMs < 1_500)
            assertEquals(0, previewCalls.get())
        } finally {
            release.countDown()
            held.close()
        }
    }

    @Test
    fun streamingVersionCheckIsCachedAndUsageProbeRunsFreshPerTurn() = runBlocking {
        val infoCalls = AtomicInteger(0)
        val usageCalls = AtomicInteger(0)
        val finalReady = AtomicBoolean(false)
        val heldRef = AtomicReference<HeldSseBody?>()
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        installStreaming(
            event = { heldRef.get()?.let { heldSse(it) } ?: json("{}", 404) },
            info = { infoCalls.incrementAndGet(); serverInfo() },
            usage = { usageCalls.incrementAndGet(); contextUsage() },
            history = { if (finalReady.get()) finalPage("Ok.") else messagePage(userMsg()) },
        )
        suspend fun runTurn(turnClient: OpenCodeClient, expectedUsage: Int) {
            val held = HeldSseBody()
            heldRef.set(held)
            updates.clear()
            try {
                val job = launchTurn(updates, turnClient = turnClient)
                waitUntil { usageCalls.get() >= expectedUsage }
                delay(80)
                finalReady.set(true)
                held.close()
                waitUntil { updates.any { it is TurnUpdate.Finished } }
                withTimeout(5_000) { job.join() }
                assertEquals("Ok.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            } finally {
                finalReady.set(false)
                held.close()
                heldRef.set(null)
            }
        }
        val first = client()
        runTurn(first, 1)
        assertEquals(1, infoCalls.get())
        assertEquals(1, usageCalls.get())
        runTurn(first, 2)
        assertEquals(1, infoCalls.get())
        assertEquals(2, usageCalls.get())
        val second = client()
        assertEquals("2.6.7", withTimeout(5_000) { second.test() })
        assertEquals(2, infoCalls.get())
        runTurn(second, 3)
        assertEquals(2, infoCalls.get())
        assertEquals(3, usageCalls.get())
    }

    @Test
    fun disabledTurnMarksTimingAndMakesNoStreamingRequests() = runBlocking {
        val historyCalls = AtomicInteger(0)
        val dispatcher = installStreaming(
            event = { sse("""{"type":"session.execution.succeeded","data":{"sessionID":"ses_1"}}""") },
            history = {
                if (historyCalls.incrementAndGet() == 1) {
                    messagePage(assistantMsg(content = textPart("Early")), userMsg())
                } else {
                    finalPage("Final")
                }
            },
        )
        val timing = TurnTiming()
        val updates = withTimeout(8_000) {
            client().turn("ses_1", "msg_prompt_1", "hello", streaming = false, timing = timing).toList()
        }
        assertEquals("Final", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
        assertTrue(updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })
        assertTrue(dispatcher.requests.none { it.url.encodedPath == "/api/info" || it.url.encodedPath.contains("context/usage") })
        assertTrue(dispatcher.requests.none {
            it.url.encodedPath == "/api/session/ses_1/message" && it.url.queryParameter("limit") == "5"
        })
        assertTrue(dispatcher.requests.filter { it.url.encodedPath == "/api/session/ses_1/message" }
            .all { it.url.queryParameter("limit") == "40" })
        val types = dispatcher.requests.first { it.url.encodedPath == "/api/event" }
            .url.queryParameterValues("types").filterNotNull()
        assertTrue(types.contains("session.execution.succeeded"))
        assertFalse(types.contains("session.text.delta") || types.contains("session.text.started"))
        val submit = timing[TurnTiming.Point.SUBMIT]
        val firstText = timing[TurnTiming.Point.FIRST_TEXT]
        val final = timing[TurnTiming.Point.FINAL]
        assertTrue(submit != null && firstText != null && final != null)
        assertTrue(submit!! <= firstText!! && firstText <= final!!)
    }

    @Test
    fun diagnosticsReportProbeFallbackReasons() = runBlocking {
        val cases = listOf(
            ProbeDiagnosticsCase(
                label = "unsupported version",
                info = { serverInfo("2.6.6") },
                expected = PlaybackReason.UNSUPPORTED_SERVER,
            ),
            ProbeDiagnosticsCase(
                label = "v1 server",
                info = { json("""{"version":"1.2.3","pid":1,"urls":[],"paths":{"tmp":"/tmp"}}""") },
                expected = PlaybackReason.UNSUPPORTED_SERVER,
            ),
            ProbeDiagnosticsCase(
                label = "malformed version",
                info = { json("""{"version":"garbage","pid":1,"urls":[],"paths":{"tmp":"/tmp"}}""") },
                expected = PlaybackReason.CHECK_UNAVAILABLE,
            ),
            ProbeDiagnosticsCase(
                label = "info unavailable",
                info = { json("""{"error":"down"}""", 503) },
                expected = PlaybackReason.CHECK_UNAVAILABLE,
            ),
            ProbeDiagnosticsCase(
                label = "info malformed",
                info = { json("""{"version":""") },
                expected = PlaybackReason.CHECK_UNAVAILABLE,
            ),
            ProbeDiagnosticsCase(
                label = "tools available",
                usage = { contextUsage(tools = """[{"label":"bash"}]""") },
                expected = PlaybackReason.TOOLS_AVAILABLE,
            ),
            ProbeDiagnosticsCase(
                label = "usage estimated",
                usage = { contextUsage(source = "estimated") },
                expected = PlaybackReason.CHECK_UNAVAILABLE,
            ),
            ProbeDiagnosticsCase(
                label = "usage wrong session",
                usage = { contextUsage(sessionId = "ses_other") },
                expected = PlaybackReason.CHECK_UNAVAILABLE,
            ),
            ProbeDiagnosticsCase(
                label = "usage malformed",
                usage = { json("""{"data":{"sessionID":""") },
                expected = PlaybackReason.CHECK_UNAVAILABLE,
            ),
        )
        for (case in cases) {
            val held = HeldSseBody()
            val updates = CopyOnWriteArrayList<TurnUpdate>()
            val finalReady = AtomicBoolean(false)
            val timing = diagnosticsTiming()
            installStreaming(
                event = { heldSse(held) },
                info = case.info ?: { serverInfo() },
                usage = case.usage ?: { contextUsage() },
                preview = { previewPage("NOPE") },
                history = { if (finalReady.get()) finalPage("Fallback.") else messagePage(userMsg()) },
            )
            try {
                val job = launchTurn(updates, timing = timing)
                waitUntil { timing.diagnostics.value?.reason != null }
                assertEquals(case.label, case.expected, timing.diagnostics.value?.reason)
                finalReady.set(true)
                held.close()
                waitUntil { updates.any { it is TurnUpdate.Finished } }
                withTimeout(5_000) { job.join() }
                assertEquals(case.label, case.expected, timing.diagnostics.value?.reason)
                assertTrue(case.label, updates.none { it is TurnUpdate.Preview || it is TurnUpdate.Invalidated })
            } finally {
                held.close()
            }
        }
    }

    @Test
    fun diagnosticsTrackActualToolExecutionWhenStreamingDisabled() = runBlocking {
        val held = HeldSseBody()
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val timing = diagnosticsTiming(false)
        val runningTool = assistantMsg(
            content = """[{"type":"tool","id":"t1","name":"bash","state":{"status":"running","input":{"cmd":"ls"},"metadata":{}}}]""",
        )
        val settledTool = assistantMsg(
            content = """[{"type":"tool","id":"t1","name":"bash","state":{"status":"completed","input":{},"content":[{"type":"text","text":"output"}]}},{"type":"text","text":"Final."}]""",
            completed = true,
            finish = "stop",
        )
        install { request ->
            val path = request.url.encodedPath
            when {
                request.method == "POST" && path == "/api/session/ses_1/prompt" -> promptAck()
                path == "/api/event" -> heldSse(held)
                path == "/api/session/ses_1/message" -> if (finalReady.get()) {
                    messagePage(idleMsg(), settledTool, userMsg())
                } else {
                    messagePage(runningTool, userMsg())
                }

                path == "/api/session/ses_1/permission" -> json("""{"data":[]}""")
                path == "/api/session/ses_1/form" -> json("""{"data":[]}""")
                else -> json("{}", 404)
            }
        }
        try {
            val job = launchTurn(updates, streaming = false, timing = timing)
            waitUntil { timing.diagnostics.value?.toolExecution == true }
            val during = timing.diagnostics.value
            assertTrue(during?.enabled == false)
            assertFalse(during?.incrementalText == true)
            finalReady.set(true)
            held.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            assertEquals("Final.", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertTrue(timing.diagnostics.value?.toolExecution == true)
        } finally {
            held.close()
        }
    }

    @Test
    fun streamingConflictingExposedPreviewReportsConflict() = runBlocking {
        val held = HeldSseBody()
        val updates = CopyOnWriteArrayList<TurnUpdate>()
        val finalReady = AtomicBoolean(false)
        val previewCalls = AtomicInteger(0)
        val timing = diagnosticsTiming()
        installStreaming(
            event = { heldSse(held) },
            preview = {
                when (previewCalls.incrementAndGet()) {
                    1, 2 -> previewPage("Ready. Draft")
                    else -> previewPage("Different answer")
                }
            },
            history = { if (finalReady.get()) finalPage("Ready. Draft") else messagePage(userMsg()) },
        )
        try {
            val job = launchTurn(updates, timing = timing)
            waitUntil { updates.any { it is TurnUpdate.Invalidated } }
            assertEquals(PlaybackReason.CONFLICT, timing.diagnostics.value?.reason)
            assertTrue(timing.diagnostics.value?.incrementalText == true)
            assertFalse(timing.diagnostics.value?.toolExecution == true)
            val invalidatedIndex = updates.indexOfFirst { it is TurnUpdate.Invalidated }
            assertTrue(updates.take(invalidatedIndex).any { it is TurnUpdate.Preview && it.text == "Ready. Draft" })
            finalReady.set(true)
            held.close()
            waitUntil { updates.any { it is TurnUpdate.Finished } }
            withTimeout(5_000) { job.join() }
            assertEquals("Ready. Draft", updates.filterIsInstance<TurnUpdate.Finished>().single().text)
            assertEquals(PlaybackReason.CONFLICT, timing.diagnostics.value?.reason)
        } finally {
            held.close()
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("Condition not met in time")
            kotlinx.coroutines.delay(20)
        }
    }
}
