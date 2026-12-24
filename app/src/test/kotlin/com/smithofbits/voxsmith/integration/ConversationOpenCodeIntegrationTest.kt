package com.smithofbits.voxsmith.integration

import com.smithofbits.voxsmith.core.*
import com.smithofbits.voxsmith.network.OpenCodeClient
import com.smithofbits.voxsmith.speech.prepareSpeech as prepareSpeechText
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.*
import java.net.*
import java.net.http.*
import java.nio.charset.StandardCharsets
import java.nio.file.*
import java.security.SecureRandom
import java.time.Duration
import java.util.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

private const val USERNAME = "opencode"
private const val PROVIDER_ID = "voxlab"
private const val MODEL_ID = "mock"
private const val MOCK_MODEL_ID = "mock-model"
private const val MOCK_REPLY = "Vox lab mock reply: loopback only."
private const val SYNTHETIC_TITLE = "Voxsmith integration synthetic session"
private const val UTTERANCE_ONE = "synthetic utterance one"
private const val UTTERANCE_TWO = "synthetic utterance two"
private const val LANGUAGE = "en-US"
private const val RATE = 1f
private const val TEST_TIMEOUT_MS = 90_000L
private const val STARTUP_TIMEOUT_MS = 30_000L
private const val STEP_TIMEOUT_MS = 20_000L

class ConversationOpenCodeIntegrationTest {
    @Test
    fun conversationCompletesTwoTurnsAgainstIsolatedOpenCode(): Unit {
        assumeTrue("Set VOXSMITH_INTEGRATION=1.", System.getenv("VOXSMITH_INTEGRATION") == "1")
        val opencode = resolveOnPath("opencode") ?: throw AssertionError("OpenCode 2.6.7 must be on PATH.")
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                LoopbackModelServer().use { model ->
                    IsolatedOpenCode(opencode, model.v1BaseUrl).use { server ->
                        server.start()
                        val sessionId = "ses_voxsmith_it_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                        server.createSyntheticSession(sessionId, SYNTHETIC_TITLE)
                        val client = OpenCodeClient.loopback(server.origin, USERNAME, server.password)
                        assertEquals("2.6.7", client.test())
                        val selected = client.sessions().items.firstOrNull { it.id == sessionId }
                            ?: throw AssertionError("Synthetic session missing from session list.")
                        assertEquals(SYNTHETIC_TITLE, selected.title)
                        assertEquals(server.cwd.toRealPath().toString(), selected.directory)

                        val input = FakeInput(listOf(UTTERANCE_ONE, UTTERANCE_TWO))
                        val output = FakeOutput()
                        val audio = FakeAudio()
                        val scope = CoroutineScope(coroutineContext + SupervisorJob())
                        val conversation = Conversation(scope, client, input, output, audio) { prepareSpeechText(it) }
                        try {
                            conversation.start(sessionId, LANGUAGE, RATE, hasMic = true)
                            conversation.state.await(STEP_TIMEOUT_MS, "two replies and listening resume") { s ->
                                s.active && s.error == null && s.phase == Phase.Listening &&
                                    output.spoken.size == 2 && input.listens == 3
                            }
                            assertEquals(
                                listOf(
                                    Line(true, UTTERANCE_ONE), Line(false, MOCK_REPLY),
                                    Line(true, UTTERANCE_TWO), Line(false, MOCK_REPLY),
                                ),
                                conversation.state.value.transcript,
                            )
                            val prepared = prepareSpeechText(MOCK_REPLY)
                            assertTrue(prepared.isNotBlank())
                            assertEquals(listOf(prepared, prepared), output.spoken)
                            assertEquals(LANGUAGE to RATE, output.prepared)

                            val messages = server.messages(sessionId)
                            assertEquals(
                                listOf("user", "assistant", "idle", "user", "assistant", "idle"),
                                messages.map { it.type },
                            )
                            val users = messages.filter { it.type == "user" }
                            assertEquals(listOf(UTTERANCE_ONE, UTTERANCE_TWO), users.map { it.text })
                            assertTrue(users.all { it.id.startsWith("msg_") })
                            assertEquals(listOf(MOCK_REPLY, MOCK_REPLY), messages.filter { it.type == "assistant" }.map { it.text })
                            assertTrue(messages.filter { it.type == "idle" }.all { it.outcome == "succeeded" })

                            assertTrue(audio.acquired && !audio.released)
                            conversation.end()
                            conversation.state.await(5_000L, "conversation cleanup") { !it.active && it.phase == Phase.Ready }
                            assertTrue(output.closed && audio.released)
                        } finally {
                            conversation.end()
                            scope.cancel()
                        }
                    }
                }
            }
        }
    }
}

private suspend fun StateFlow<CallState>.await(timeoutMs: Long, description: String, predicate: (CallState) -> Boolean): CallState =
    withTimeoutOrNull(timeoutMs) {
        first { state ->
            if (state.phase == Phase.Error) throw AssertionError("Conversation failed: ${state.error ?: "unknown error"}")
            predicate(state)
        }
    } ?: throw AssertionError("Timed out waiting for $description.")

private fun resolveOnPath(name: String): Path? =
    System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).asSequence()
        .filter { it.isNotBlank() }.map { Path.of(it, name) }
        .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }?.toAbsolutePath()

private fun newPassword(): String =
    ByteArray(32).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

private fun basicAuth(username: String, password: String): String =
    "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(StandardCharsets.UTF_8))

private class LoopbackModelServer : Closeable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private val executor = Executors.newFixedThreadPool(2) { Thread(it, "voxsmith-it-mock").apply { isDaemon = true } }
    val v1BaseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

    init {
        server.executor = executor
        server.createContext("/v1/chat/completions") { exchange -> handleCompletion(exchange) }
        server.start()
    }

    private fun handleCompletion(exchange: HttpExchange) {
        try {
            exchange.requestBody.use { it.readBytes() }
            val id = "chatcmpl-${UUID.randomUUID()}"
            val created = System.currentTimeMillis() / 1000L
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            fun send(payload: String) { out.write("data: $payload\n\n".toByteArray(StandardCharsets.UTF_8)); out.flush() }
            fun event(delta: String, finish: String = "null") = send(
                """{"id":"$id","object":"chat.completion.chunk","created":$created,"model":"$MOCK_MODEL_ID","choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]}""",
            )
            event("""{"role":"assistant","content":""}""")
            val parts = MOCK_REPLY.split(" ").mapIndexed { i, word -> if (i == 0) word else " $word" }
            parts.forEach { event("""{"content":${JsonPrimitive(it)}}""") }
            event("{}", "\"stop\"")
            send("""{"id":"$id","object":"chat.completion.chunk","created":$created,"model":"$MOCK_MODEL_ID","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":${parts.size},"total_tokens":${10 + parts.size}}}""")
            send("[DONE]")
        } catch (_: IOException) {
        } finally {
            exchange.close()
        }
    }

    override fun close() { try { server.stop(0) } finally { executor.shutdownNow() } }
}

private data class WireMessage(val id: String, val type: String, val text: String?, val outcome: String?)

private class IsolatedOpenCode(private val executable: Path, private val modelBaseUrl: String) : Closeable {
    private val root: Path = Files.createTempDirectory("voxsmith-opencode-it-")
    val cwd: Path = root.resolve("cwd")
    val password: String = newPassword()
    private val authorization = basicAuth(USERNAME, password)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private var process: Process? = null
    private var port = 0
    val origin: String get() = "http://127.0.0.1:$port"

    fun start() {
        listOf(root.resolve("home"), root.resolve("xdg/config/opencode"), root.resolve("xdg/data"),
            root.resolve("xdg/state"), root.resolve("xdg/cache"), root.resolve("run"), root.resolve("tmp"), cwd)
            .forEach { Files.createDirectories(it) }
        port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val config = """
            {"update":"disable","snapshots":false,"model":"$PROVIDER_ID/$MODEL_ID","plugins":["-opencode.provider.*"],
             "providers":{"$PROVIDER_ID":{"name":"Voxsmith Integration Loopback Model","package":"@opencode/ai/providers/openai-compatible",
             "settings":{"baseURL":${JsonPrimitive(modelBaseUrl)}},"models":{"$MODEL_ID":{"modelID":"$MOCK_MODEL_ID","name":"Voxsmith IT Mock",
             "capabilities":{"tools":true,"input":["text"],"output":["text"]},"limit":{"context":32768,"output":8192}}}}}}
        """.trimIndent()
        Files.writeString(root.resolve("xdg/config/opencode/opencode.json"), config, StandardCharsets.UTF_8)
        val env = mapOf(
            "HOME" to root.resolve("home").toString(), "XDG_CONFIG_HOME" to root.resolve("xdg/config").toString(),
            "XDG_DATA_HOME" to root.resolve("xdg/data").toString(), "XDG_STATE_HOME" to root.resolve("xdg/state").toString(),
            "XDG_CACHE_HOME" to root.resolve("xdg/cache").toString(), "XDG_RUNTIME_DIR" to root.resolve("run").toString(),
            "TMPDIR" to root.resolve("tmp").toString(), "PATH" to "/usr/local/bin:/usr/bin:/bin", "NO_COLOR" to "1",
            "OPENCODE_DISABLE_AUTOUPDATE" to "1", "OPENCODE_DISABLE_MODELS_FETCH" to "1",
            "OPENCODE_DISABLE_FREE_MODELS" to "1", "OPENCODE_DISABLE_CHANNEL_DB" to "1",
            "OPENCODE_DB" to root.resolve("opencode.db").toString(), "OPENCODE_SERVER_PASSWORD" to password,
            "HTTP_PROXY" to "http://127.0.0.1:9", "HTTPS_PROXY" to "http://127.0.0.1:9",
            "NO_PROXY" to "127.0.0.1,localhost,::1",
        )
        val builder = ProcessBuilder(executable.toString(), "serve", "--hostname", "127.0.0.1", "--port", port.toString())
            .directory(cwd.toFile()).redirectErrorStream(true)
            .redirectOutput(root.resolve("opencode.log").toFile())
        builder.environment().apply { clear(); putAll(env) }
        process = builder.start()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTUP_TIMEOUT_MS)
        while (System.nanoTime() < deadline) {
            val running = process ?: error("OpenCode was not started.")
            check(running.isAlive) { "OpenCode exited during startup (${running.exitValue()})." }
            val ready = try {
                getJson("/api/model").let { it.statusCode() == 200 && "\"providerID\":\"$PROVIDER_ID\"" in it.body() && "\"id\":\"$MODEL_ID\"" in it.body() }
            } catch (_: IOException) { false }
            if (ready) return
            Thread.sleep(100)
        }
        throw AssertionError("OpenCode did not become ready.")
    }

    fun createSyntheticSession(id: String, title: String) {
        val body = """{"id":${JsonPrimitive(id)},"title":${JsonPrimitive(title)},"location":{"directory":${JsonPrimitive(cwd.toRealPath().toString())}}}"""
        val request = HttpRequest.newBuilder(URI.create("$origin/api/session"))
            .header("Authorization", authorization).header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        check(response.statusCode() == 200) { "Session setup failed (HTTP ${response.statusCode()})." }
        check(Json.parseToJsonElement(response.body()).jsonObject["data"]?.jsonObject?.optString("id") == id) {
            "Session setup returned an unexpected id."
        }
    }

    fun messages(sessionId: String): List<WireMessage> {
        val response = getJson("/api/session/$sessionId/message?order=asc")
        check(response.statusCode() == 200) { "Message history failed (HTTP ${response.statusCode()})." }
        val data = Json.parseToJsonElement(response.body()).jsonObject["data"]?.jsonArray
            ?: throw AssertionError("Message history response was missing data.")
        return data.map { element ->
            val message = element.jsonObject
            val type = message.optString("type") ?: throw AssertionError("Message missing type.")
            val id = message.optString("id") ?: throw AssertionError("Message missing id.")
            val text = when (type) {
                "user" -> message.optString("text")
                "assistant" -> (message["content"] as? JsonArray)?.mapNotNull { part ->
                    val obj = part as? JsonObject ?: return@mapNotNull null
                    if (obj.optString("type") == "text") obj.optString("text") else null
                }?.joinToString("\n")
                else -> null
            }
            WireMessage(id, type, text, if (type == "idle") message.optString("outcome") else null)
        }
    }

    private fun getJson(path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create(origin + path))
            .header("Authorization", authorization).header("Accept", "application/json")
            .timeout(Duration.ofSeconds(3)).GET().build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
    )

    override fun close() {
        val running = process
        process = null
        try {
            if (running != null) {
                running.destroy()
                if (!running.waitFor(5, TimeUnit.SECONDS)) { running.destroyForcibly(); running.waitFor(5, TimeUnit.SECONDS) }
            }
        } finally {
            val paths = Files.walk(root)
            try { paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } } finally { paths.close() }
        }
    }
}

private fun JsonObject.optString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private class FakeInput(private val utterances: List<String>) : VoiceInput {
    var listens = 0
    override suspend fun listen(language: String, onEnd: () -> Unit): String =
        if (listens++ < utterances.size) { onEnd(); utterances[listens - 1] } else awaitCancellation()
    override fun stop() = Unit
}

private class FakeOutput : VoiceOutput {
    var prepared: Pair<String, Float>? = null
    val spoken = mutableListOf<String>()
    var closed = false
    override suspend fun prepare(language: String, rate: Float) { prepared = language to rate }
    override suspend fun speak(text: String) { spoken += text }
    override fun stop() = Unit
    override fun close() { closed = true }
}

private class FakeAudio : CallAudio {
    var acquired = false; var released = false
    override val routes: StateFlow<List<Route>> = MutableStateFlow(listOf(Route(1, "Loopback")))
    override val selected: StateFlow<Int?> = MutableStateFlow<Int?>(null)
    override fun acquire(onLost: () -> Unit) { acquired = true }
    override fun select(id: Int?): Boolean = true
    override fun release() { released = true }
}
