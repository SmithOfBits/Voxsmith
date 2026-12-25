package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.Request as CoreRequest
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024
internal const val MAX_EVENT_LINE_BYTES = 1024L * 1024

internal data class PromptAck(val id: String, val sessionId: String, val type: String)

internal data class MessagesPage(val messages: List<WireMessage>, val next: String?)

internal data class WireMessage(
    val id: String,
    val type: String,
    val textParts: List<String>,
    val outcome: String?,
    val completed: Boolean = false,
    val hasError: Boolean = false,
    val finish: String? = null,
    val partTypes: List<String> = emptyList(),
    val hasRetry: Boolean = false,
    val toolExecuted: Boolean = false,
)

internal fun isFinalAssistant(message: WireMessage): Boolean =
    message.completed && !message.hasError &&
        message.finish != "tool-calls" && message.finish != "error" && message.finish != "content-filter"

internal fun parseOrigin(origin: String, allowLoopback: Boolean): HttpUrl {
    if (origin.isEmpty() || origin.any { it.isWhitespace() || it.isISOControl() }) {
        throw IllegalArgumentException("Invalid server origin.")
    }
    if (origin.contains('?') || origin.contains('#') || origin.contains('\\')) {
        throw IllegalArgumentException("Origin must not include a query, fragment, or backslash.")
    }
    val schemeEnd = origin.indexOf("://")
    if (schemeEnd <= 0) throw IllegalArgumentException("Origin must be an absolute origin.")
    val scheme = origin.substring(0, schemeEnd).lowercase()
    val expectedScheme = if (allowLoopback) "http" else "https"
    if (scheme != expectedScheme) {
        throw IllegalArgumentException(
            if (allowLoopback) "Loopback origin must use HTTP on 127.0.0.1." else "Origin must use HTTPS.",
        )
    }
    val afterScheme = origin.substring(schemeEnd + 3)
    val slash = afterScheme.indexOf('/')
    val authority = if (slash >= 0) afterScheme.substring(0, slash) else afterScheme
    val path = if (slash >= 0) afterScheme.substring(slash) else ""
    if (path.isNotEmpty() && path != "/") {
        throw IllegalArgumentException("Origin must not include a path.")
    }
    if (authority.isEmpty()) throw IllegalArgumentException("Origin must include a host.")
    if (authority.contains('@')) throw IllegalArgumentException("Origin must not include user info.")
    val normalized = if (origin.endsWith("/")) origin.dropLast(1) else origin
    val url = normalized.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid server origin.")
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
        throw IllegalArgumentException("Origin must not include user info.")
    }
    if (url.query != null || url.fragment != null) {
        throw IllegalArgumentException("Origin must not include a query or fragment.")
    }
    if (url.encodedPath != "/") throw IllegalArgumentException("Origin must not include a path.")
    if (url.host.isEmpty()) throw IllegalArgumentException("Origin must include a host.")
    if (allowLoopback) {
        if (url.host != "127.0.0.1" || url.scheme != "http") {
            throw IllegalArgumentException("Loopback origin must use HTTP on 127.0.0.1.")
        }
    } else if (url.scheme != "https") {
        throw IllegalArgumentException("Origin must use HTTPS.")
    }
    return url
}

internal fun validateCredentials(username: String, password: String) {
    if (username.isBlank() || password.isBlank()) {
        throw IllegalArgumentException("Username and password are required.")
    }
    if (username.contains(':')) {
        throw IllegalArgumentException("Username must not contain ':'.")
    }
    if ((username + password).any { it == '\r' || it == '\n' || it == '\u0000' }) {
        throw IllegalArgumentException("Credentials contain invalid characters.")
    }
}

internal fun validatePairCode(code: String) {
    if (code.isBlank() || isDotSegment(code) || code.any { it.isWhitespace() || it.isISOControl() }) {
        throw IllegalArgumentException("Pairing code is required.")
    }
    if (code.contains("://") || code.contains('/') || code.contains('?') || code.contains('#') || code.contains('\\')) {
        throw IllegalArgumentException("Enter the raw pairing code, not a URL.")
    }
}

internal fun requireSessionId(sessionId: String) {
    if (sessionId.isBlank() || isDotSegment(sessionId) ||
        sessionId.any { it.isISOControl() || it.isWhitespace() }
    ) {
        throw VoiceFailure("Invalid session id.")
    }
}

internal fun requirePromptId(promptId: String) {
    if (!promptId.startsWith("msg_") || promptId.length <= 4 ||
        promptId.any { it.isISOControl() || it.isWhitespace() }
    ) {
        throw VoiceFailure("Invalid prompt id.")
    }
}

internal fun requireRequestId(id: String) {
    if (id.isBlank() || isDotSegment(id) || id.any { it.isISOControl() || it.isWhitespace() }) {
        throw VoiceFailure("Invalid request.")
    }
}

private fun isDotSegment(value: String): Boolean = value == "." || value == ".."

internal fun parsePairToken(body: ByteArray): String {
    val token = parseJsonObject(body).requireString("token")
    if (token.isBlank()) throw protocolFailure()
    return token
}

internal fun parseServerInfo(body: ByteArray): String {
    val root = parseJsonObject(body)
    val version = root.requireString("version")
    if (!isV2Version(version)) throw VoiceFailure("The server is not an OpenCode V2 server.")
    root.requireNumber("pid")
    root.optionalArray("urls")?.forEach { element ->
        if (element !is JsonPrimitive || !element.isString) throw protocolFailure()
    }
    root.optionalObject("paths")?.requireString("tmp")
    return version
}

internal fun reportedServerVersion(body: ByteArray): String? = try {
    parseJsonObject(body).stringOrNull("version")?.takeIf { it.isNotBlank() }
} catch (_: VoiceFailure) {
    null
}

internal fun isNumericVersion(version: String): Boolean {
    val core = version.substringBefore('-').substringBefore('+')
    val parts = core.split('.')
    return parts.size >= 2 &&
        parts.all { part -> part.isNotEmpty() && part.all { it in '0'..'9' } }
}

internal fun isV2Version(version: String): Boolean {
    val core = version.substringBefore('-').substringBefore('+')
    val parts = core.split('.')
    return isNumericVersion(version) && parts[0] == "2"
}

internal fun parsePromptAck(body: ByteArray): PromptAck {
    val data = parseJsonObject(body).requireObject("data")
    return PromptAck(
        id = data.requireString("id"),
        sessionId = data.requireString("sessionID"),
        type = data.requireString("type"),
    )
}

internal fun parseSessionPage(body: ByteArray): SessionPage {
    val root = parseJsonObject(body)
    val data = root.requireArray("data")
    val cursorNext = parseCursorNext(root)
    val items = ArrayList<Session>()
    for (element in data) {
        val obj = element as? JsonObject ?: throw protocolFailure()
        val id = obj.requireString("id")
        val projectId = obj.requireString("projectID")
        if (id.isBlank() || projectId.isBlank()) throw protocolFailure()
        val title = obj.optionalString("title") ?: ""
        val directory = obj.requireObject("location").requireString("directory")
        if (directory.isBlank()) throw protocolFailure()
        val time = obj.optionalObject("time")
        if (time != null) time.optionalNumber("archived")
        val archived = time?.get("archived")?.let { it !is JsonNull } ?: false
        if (archived) continue
        if (obj.optionalString("parentID") != null) continue
        items += Session(id = id, title = title, directory = directory, projectId = projectId)
    }
    val next = if (data.isEmpty()) null else cursorNext?.takeIf { it.isNotEmpty() }
    return SessionPage(items = items, next = next)
}

internal fun parseSessionBusy(body: ByteArray, sessionId: String): Boolean {
    val data = parseJsonObject(body).requireObject("data")
    val id = data.requireString("id")
    if (id.isBlank()) throw protocolFailure()
    if (id != sessionId) throw VoiceFailure("The server returned an unexpected response.")
    val time = data.optionalObject("time")
    val busy = time?.optionalNumber("busy")
    val idle = time?.optionalNumber("idle")
    return busy != null && (idle == null || busy > idle)
}

internal fun parsePermissions(body: ByteArray, sessionId: String): List<CoreRequest> {
    val data = parseJsonObject(body).requireArray("data")
    val result = ArrayList<CoreRequest>()
    for (element in data) {
        val obj = element as? JsonObject ?: throw protocolFailure()
        val id = obj.requireString("id")
        val requestSession = obj.requireString("sessionID")
        val action = obj.requireString("action")
        val resources = obj.requireArray("resources").stringList()
        val message = obj.optionalString("message")
        if (id.isBlank()) throw protocolFailure()
        if (requestSession != sessionId) continue
        val detail = buildList {
            if (!message.isNullOrBlank()) add(message.trim())
            addAll(resources)
        }.joinToString("\n")
        result += CoreRequest(
            id = id,
            title = action.ifBlank { "Permission request" },
            detail = detail,
            kind = RequestKind.PERMISSION,
            options = linkedMapOf("once" to "Allow once", "reject" to "Reject"),
        )
    }
    return result
}

internal fun parseForms(body: ByteArray, sessionId: String): List<CoreRequest> {
    val data = parseJsonObject(body).requireArray("data")
    val result = ArrayList<CoreRequest>()
    for (element in data) {
        val obj = element as? JsonObject ?: throw protocolFailure()
        val id = obj.requireString("id")
        val requestSession = obj.requireString("sessionID")
        val title = obj.optionalString("title") ?: ""
        val fields = obj.requireArray("fields").map { fieldElement ->
            parseFormField(fieldElement as? JsonObject ?: throw protocolFailure())
        }
        if (id.isBlank()) throw protocolFailure()
        if (requestSession != sessionId) continue
        val simple = fields.singleOrNull()?.takeIf {
            it.type == "string" && it.key.isNotBlank() && !it.hidden && !it.hasConditions
        }
        if (simple != null) {
            val options = linkedMapOf<String, String>()
            for (option in simple.options) options[option.value] = option.label
            result += CoreRequest(
                id = id,
                title = title,
                detail = simple.description?.takeIf { it.isNotBlank() }
                    ?: simple.title?.takeIf { it.isNotBlank() }
                    ?: "",
                kind = RequestKind.QUESTION,
                options = options,
                fieldKey = simple.key,
                custom = options.isEmpty() || simple.custom,
            )
        } else {
            result += CoreRequest(
                id = id,
                title = title,
                detail = "Complete this request in another OpenCode client.",
                kind = RequestKind.EXTERNAL,
            )
        }
    }
    return result
}

internal fun parseMessagesPage(body: ByteArray): MessagesPage {
    val root = parseJsonObject(body)
    val data = root.requireArray("data")
    val messages = data.map { element ->
        parseWireMessage(element as? JsonObject ?: throw protocolFailure())
    }
    return MessagesPage(messages = messages, next = parseCursorNext(root))
}

private class FormFieldInfo(
    val key: String,
    val type: String,
    val title: String?,
    val description: String?,
    val hidden: Boolean,
    val hasConditions: Boolean,
    val custom: Boolean,
    val options: List<FormOptionInfo>,
)

private class FormOptionInfo(val value: String, val label: String)

private fun parseFormField(obj: JsonObject): FormFieldInfo {
    val key = obj.requireString("key")
    val type = obj.requireString("type")
    val conditions = obj.optionalArray("when")
    val options = obj.optionalArray("options")?.map { optionElement ->
        val option = optionElement as? JsonObject ?: throw protocolFailure()
        val value = option.requireString("value")
        FormOptionInfo(value = value, label = option.optionalString("label") ?: value)
    } ?: emptyList()
    return FormFieldInfo(
        key = key,
        type = type,
        title = obj.optionalString("title"),
        description = obj.optionalString("description"),
        hidden = obj.optionalBoolean("hidden") ?: false,
        hasConditions = conditions != null && conditions.isNotEmpty(),
        custom = obj.optionalBoolean("custom") ?: false,
        options = options,
    )
}

private fun parseWireMessage(obj: JsonObject): WireMessage {
    val id = obj.requireString("id")
    val type = obj.requireString("type")
    if (id.isBlank() || type.isBlank()) throw protocolFailure()
    var textParts: List<String> = emptyList()
    var partTypes: List<String> = emptyList()
    var completed = false
    var hasError = false
    var hasRetry = false
    var finish: String? = null
    var outcome: String? = null
    var toolExecuted = false
    when (type) {
        "assistant" -> {
            val content = obj.optionalArray("content") ?: JsonArray(emptyList())
            val resolvedPartTypes = ArrayList<String>(content.size)
            val resolvedTextParts = ArrayList<String>()
            for (partElement in content) {
                val part = partElement as? JsonObject ?: throw protocolFailure()
                val partType = part.requireString("type")
                resolvedPartTypes += partType
                when (partType) {
                    "text" -> resolvedTextParts += part.requireString("text")
                    "tool" -> if (!toolExecuted && toolPartExecuted(part)) toolExecuted = true
                }
            }
            textParts = resolvedTextParts
            partTypes = resolvedPartTypes
            val time = obj.optionalObject("time")
            completed = time?.optionalNumber("completed") != null
            val error = obj["error"]
            hasError = error != null && error !is JsonNull
            val retry = obj["retry"]
            hasRetry = retry != null && retry !is JsonNull
            finish = obj.optionalString("finish")
        }

        "idle" -> outcome = obj.optionalString("outcome")
    }
    return WireMessage(
        id = id,
        type = type,
        textParts = textParts,
        outcome = outcome,
        completed = completed,
        hasError = hasError,
        finish = finish,
        partTypes = partTypes,
        hasRetry = hasRetry,
        toolExecuted = toolExecuted,
    )
}

private fun toolPartExecuted(part: JsonObject): Boolean {
    val state = part["state"] as? JsonObject ?: return false
    val status = state.stringOrNull("status") ?: return false
    if (status == "running" || status == "completed") return true
    if (status != "error" && status != "failed") return false
    val time = part["time"] as? JsonObject ?: return false
    val ran = time["ran"] ?: return false
    if (ran is JsonNull) return false
    val primitive = ran as? JsonPrimitive ?: return false
    if (primitive.isString) return false
    return primitive.content.toDoubleOrNull()?.isFinite() == true
}

internal enum class StreamingUsageCheck { ELIGIBLE, TOOLS_AVAILABLE, CHECK_UNAVAILABLE }

internal fun classifyStreamingEligibility(body: ByteArray, sessionId: String): StreamingUsageCheck {
    val root = try {
        parseJsonObject(body)
    } catch (_: VoiceFailure) {
        return StreamingUsageCheck.CHECK_UNAVAILABLE
    }
    val data = root["data"] as? JsonObject ?: return StreamingUsageCheck.CHECK_UNAVAILABLE
    val id = data.stringOrNull("sessionID") ?: return StreamingUsageCheck.CHECK_UNAVAILABLE
    if (id != sessionId) return StreamingUsageCheck.CHECK_UNAVAILABLE
    val prompt = data["prompt"] as? JsonObject ?: return StreamingUsageCheck.CHECK_UNAVAILABLE
    if (prompt.stringOrNull("source") != "live") return StreamingUsageCheck.CHECK_UNAVAILABLE
    val tools = prompt["tools"] as? JsonArray ?: return StreamingUsageCheck.CHECK_UNAVAILABLE
    return if (tools.isEmpty()) StreamingUsageCheck.ELIGIBLE else StreamingUsageCheck.TOOLS_AVAILABLE
}

private fun parseCursorNext(root: JsonObject): String? {
    val cursorElement = root["cursor"] ?: return null
    if (cursorElement is JsonNull) return null
    val cursor = cursorElement as? JsonObject ?: throw protocolFailure()
    val nextElement = cursor["next"] ?: return null
    if (nextElement is JsonNull) return null
    val primitive = nextElement as? JsonPrimitive ?: throw protocolFailure()
    if (!primitive.isString) throw protocolFailure()
    return primitive.content
}

internal fun protocolFailure(): VoiceFailure =
    VoiceFailure("The server returned an unexpected response.")

private fun parseJsonObject(body: ByteArray): JsonObject {
    val text = try {
        body.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
        throw protocolFailure()
    }
    val element = try {
        Json.parseToJsonElement(text)
    } catch (_: Exception) {
        throw protocolFailure()
    }
    return element as? JsonObject ?: throw protocolFailure()
}

internal fun JsonObject.stringOrNull(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun JsonObject.requireString(key: String): String = stringOrNull(key) ?: throw protocolFailure()

private fun JsonObject.optionalString(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: throw protocolFailure()
    if (!primitive.isString) throw protocolFailure()
    return primitive.content
}

private fun JsonObject.requireObject(key: String): JsonObject {
    val element = this[key] ?: throw protocolFailure()
    if (element is JsonNull) throw protocolFailure()
    return element as? JsonObject ?: throw protocolFailure()
}

private fun JsonObject.optionalObject(key: String): JsonObject? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return element as? JsonObject ?: throw protocolFailure()
}

private fun JsonObject.requireArray(key: String): JsonArray {
    val element = this[key] ?: throw protocolFailure()
    if (element is JsonNull) throw protocolFailure()
    return element as? JsonArray ?: throw protocolFailure()
}

private fun JsonObject.optionalArray(key: String): JsonArray? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return element as? JsonArray ?: throw protocolFailure()
}

private fun JsonObject.requireNumber(key: String): Double =
    optionalNumber(key) ?: throw protocolFailure()

private fun JsonObject.optionalNumber(key: String): Double? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: throw protocolFailure()
    if (primitive.isString) throw protocolFailure()
    return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw protocolFailure()
}

private fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: throw protocolFailure()
    if (primitive.isString) throw protocolFailure()
    return when (primitive.content) {
        "true" -> true
        "false" -> false
        else -> throw protocolFailure()
    }
}

private fun JsonArray.stringList(): List<String> = map { element ->
    val primitive = element as? JsonPrimitive ?: throw protocolFailure()
    if (!primitive.isString) throw protocolFailure()
    primitive.content
}
