package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.PlaybackReason
import com.smithofbits.voxsmith.core.TurnTiming
import com.smithofbits.voxsmith.core.TurnUpdate

internal sealed interface PreviewSnapshot {
    data object AnchorMissing : PreviewSnapshot
    data object Waiting : PreviewSnapshot
    data class Pending(val messageId: String) : PreviewSnapshot
    data class Text(val messageId: String, val text: String) : PreviewSnapshot
    data class FinishedMessage(val messageId: String, val text: String) : PreviewSnapshot
    data object Settled : PreviewSnapshot
    data object Invalid : PreviewSnapshot
}

internal fun isPreviewSafeAssistant(message: WireMessage): Boolean {
    if (message.type != "assistant" || message.hasError || message.hasRetry || !isFinalAssistant(message)) {
        return false
    }
    var textParts = 0
    for (partType in message.partTypes) {
        when (partType) {
            "text" -> if (++textParts > 1) return false
            "reasoning" -> Unit
            else -> return false
        }
    }
    return textParts == 1 && message.textParts.singleOrNull()?.isNotBlank() == true
}

internal fun isRunningPartialText(message: WireMessage): Boolean {
    if (message.type != "assistant" || message.completed || message.finish != null ||
        message.hasError || message.hasRetry
    ) {
        return false
    }
    var textParts = 0
    for (partType in message.partTypes) {
        when (partType) {
            "text" -> if (++textParts > 1) return false
            "reasoning" -> Unit
            else -> return false
        }
    }
    return textParts == 1 && message.textParts.singleOrNull()?.isNotBlank() == true
}

internal fun hasExecutedToolBeforeIdle(messages: List<WireMessage>, promptId: String): Boolean {
    val anchorIndex = messages.indexOfFirst { it.id == promptId }
    if (anchorIndex < 0) return false
    if (messages.count { it.id == promptId } > 1) return false
    val anchor = messages[anchorIndex]
    if (anchor.type != "user") return false
    val newer = messages.subList(0, anchorIndex).asReversed()
    for (message in newer) {
        if (message.type == "idle" || message.type == "user") return false
        if (message.type == "assistant" && message.toolExecuted) return true
    }
    return false
}

internal fun extractPreviewSnapshot(
    messages: List<WireMessage>,
    promptId: String,
    onAssistantText: () -> Unit = {},
): PreviewSnapshot {
    val anchorIndex = messages.indexOfFirst { it.id == promptId }
    if (anchorIndex < 0) return PreviewSnapshot.AnchorMissing
    if (messages.count { it.id == promptId } > 1) return PreviewSnapshot.Invalid
    val anchor = messages[anchorIndex]
    if (anchor.type != "user") return PreviewSnapshot.Invalid
    val newer = messages.subList(0, anchorIndex).asReversed()

    var notifiedText = false
    var assistant: WireMessage? = null
    for (message in newer) {
        if (!notifiedText && message.type == "assistant" && message.textParts.any { it.isNotBlank() }) {
            onAssistantText()
            notifiedText = true
        }
        when (message.type) {
            "idle" -> return PreviewSnapshot.Settled
            "assistant" -> {
                if (assistant != null) return PreviewSnapshot.Invalid
                assistant = message
            }

            else -> return PreviewSnapshot.Invalid
        }
    }
    val message = assistant ?: return PreviewSnapshot.Waiting
    if (message.hasError || message.hasRetry) return PreviewSnapshot.Invalid

    var textPartCount = 0
    for (partType in message.partTypes) {
        when (partType) {
            "text" -> if (++textPartCount > 1) return PreviewSnapshot.Invalid
            "reasoning" -> Unit
            else -> return PreviewSnapshot.Invalid
        }
    }
    val text = message.textParts.singleOrNull() ?: ""
    if (message.completed || message.finish != null) {
        if (!isFinalAssistant(message) || textPartCount != 1 || text.isBlank()) return PreviewSnapshot.Invalid
        return PreviewSnapshot.FinishedMessage(message.id, text)
    }
    return if (textPartCount == 1 && text.isNotEmpty()) {
        PreviewSnapshot.Text(message.id, text)
    } else {
        PreviewSnapshot.Pending(message.id)
    }
}

internal class PreviewPolicy(private val timing: TurnTiming? = null) {
    private var stopped = false
    private var messageId: String? = null
    private var exposedMessageId: String? = null
    private var observedText: String? = null
    private var exposedText: String = ""

    @Synchronized
    fun shouldStop(): Boolean = stopped

    @Synchronized
    fun exposedMessageId(): String? = if (exposedText.isEmpty()) null else exposedMessageId

    @Synchronized
    fun onSnapshot(snapshot: PreviewSnapshot): TurnUpdate? {
        if (stopped) return null
        return when (snapshot) {
            PreviewSnapshot.AnchorMissing ->
                if (messageId != null || exposedText.isNotEmpty()) invalidate() else null

            PreviewSnapshot.Waiting ->
                if (messageId != null) invalidate() else null

            is PreviewSnapshot.Pending -> onPending(snapshot.messageId)
            is PreviewSnapshot.Text -> {
                if (snapshot.text.isNotBlank()) timing?.incrementalText()
                onText(snapshot.messageId, snapshot.text)
            }
            is PreviewSnapshot.FinishedMessage -> onFinished(snapshot)
            PreviewSnapshot.Settled -> {
                stopped = true
                null
            }

            PreviewSnapshot.Invalid -> invalidate()
        }
    }

    private fun onPending(id: String): TurnUpdate? {
        if (messageId != null && messageId != id) return invalidate()
        messageId = id
        if (!observedText.isNullOrEmpty()) return invalidate()
        observedText = null
        return null
    }

    private fun onText(id: String, text: String): TurnUpdate? {
        if (messageId != null && messageId != id) return invalidate()
        messageId = id
        if (text.isEmpty()) {
            if (!observedText.isNullOrEmpty()) return invalidate()
            observedText = null
            return null
        }
        val previous = observedText
        if (previous.isNullOrEmpty()) {
            observedText = text
            return null
        }
        if (!text.startsWith(previous)) {
            stopped = true
            if (exposedText.isNotEmpty() && !compatible(exposedText, text)) {
                return invalidate(PlaybackReason.CONFLICT)
            }
            timing?.fallback(PlaybackReason.AMBIGUOUS)
            return null
        }
        observedText = text
        if (previous.isNotBlank() && previous != exposedText) {
            exposedText = previous
            exposedMessageId = messageId
            return TurnUpdate.Preview(previous)
        }
        return null
    }

    private fun onFinished(snapshot: PreviewSnapshot.FinishedMessage): TurnUpdate? {
        if (messageId != null && messageId != snapshot.messageId) {
            return invalidate(
                if (exposedText.isNotEmpty()) PlaybackReason.CONFLICT else PlaybackReason.AMBIGUOUS,
            )
        }
        messageId = snapshot.messageId
        stopped = true
        if (exposedText.isEmpty() || compatible(exposedText, snapshot.text)) return null
        return invalidate(PlaybackReason.CONFLICT)
    }

    private fun clearExposed(): Boolean {
        if (exposedText.isEmpty()) return false
        exposedText = ""
        exposedMessageId = null
        return true
    }

    private fun invalidate(reason: PlaybackReason? = PlaybackReason.AMBIGUOUS): TurnUpdate? {
        if (reason != null) timing?.fallback(reason)
        stopped = true
        observedText = null
        return if (clearExposed()) TurnUpdate.Invalidated else null
    }

    @Synchronized
    fun disable(): TurnUpdate? = invalidate(null)

    @Synchronized
    fun fallback() {
        stopped = true
    }

    @Synchronized
    fun onFinal(structurallyValid: Boolean): TurnUpdate? {
        stopped = true
        if (!structurallyValid && exposedText.isNotEmpty()) {
            return invalidate(PlaybackReason.CONFLICT)
        }
        clearExposed()
        return null
    }

    private fun compatible(prefix: String, full: String): Boolean {
        val trimmed = prefix.trim()
        return trimmed.isEmpty() || full.trim().startsWith(trimmed)
    }
}
