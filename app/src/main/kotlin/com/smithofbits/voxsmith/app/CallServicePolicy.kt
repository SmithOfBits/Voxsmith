package com.smithofbits.voxsmith.app

import android.app.NotificationManager
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Phase

internal sealed interface CallStartDecision {
    data object Duplicate : CallStartDecision
    data object Stale : CallStartDecision
    data class Start(val replacesActive: Boolean) : CallStartDecision
}

internal sealed interface DisplayUpdateDecision {
    data object None : DisplayUpdateDecision
    data object PostNow : DisplayUpdateDecision
    data class Schedule(val delayMs: Long) : DisplayUpdateDecision
}

internal sealed interface ConfirmDecision {
    data class Retry(val delayMs: Long) : ConfirmDecision
    data object TimedOut : ConfirmDecision
}

internal enum class CallServiceLoss {
    NOTIFICATIONS,
    MICROPHONE,
    NOTIFICATION_FAILED,
    PROMOTION_REJECTED,
    MONITOR_FAILED,
    NOTIFICATION_TIMEOUT,
    NOTIFICATION_GONE,
    START_FAILED,
    UPDATE_FAILED,
    SERVICE_STOPPED,
}

/**
 * Pure service decisions: stale/duplicate starts, bounded notification confirmation, throttled
 * display updates, notification-loss broadcasts, and fixed user-facing failure messages.
 */
internal object CallServicePolicy {
    val INITIAL_CONNECTING_STATE = CallState(active = true, phase = Phase.Connecting)

    const val CONFIRM_TIMEOUT_MS = 1_500L
    const val CONFIRM_INTERVAL_MS = 50L
    const val MIN_UPDATE_INTERVAL_MS = 500L

    fun startDecision(requested: String?, owner: String?, active: String?): CallStartDecision {
        if (requested.isNullOrBlank() || requested != owner) return CallStartDecision.Stale
        return if (requested == active) {
            CallStartDecision.Duplicate
        } else {
            CallStartDecision.Start(replacesActive = !active.isNullOrBlank())
        }
    }

    fun taskRemovalTarget(
        activeToken: String?,
        activeOwnerToken: String?,
        sameOwner: Boolean,
    ): String? {
        if (!sameOwner || activeToken.isNullOrBlank()) return null
        return activeToken.takeIf { it == activeOwnerToken }
    }

    fun confirmStep(elapsedMs: Long): ConfirmDecision {
        val elapsed = elapsedMs.coerceAtLeast(0L)
        if (elapsed >= CONFIRM_TIMEOUT_MS) return ConfirmDecision.TimedOut
        val remaining = CONFIRM_TIMEOUT_MS - elapsed
        return ConfirmDecision.Retry(minOf(CONFIRM_INTERVAL_MS, remaining))
    }

    fun relevantNotificationBroadcast(
        action: String?,
        channelId: String?,
        targetChannelId: String,
    ): Boolean = when (action) {
        NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED -> true
        NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED ->
            channelId == null || channelId == targetChannelId
        NotificationManager.ACTION_NOTIFICATION_CHANNEL_GROUP_BLOCK_STATE_CHANGED -> true
        else -> false
    }

    fun message(loss: CallServiceLoss): String = when (loss) {
        CallServiceLoss.NOTIFICATIONS -> "Notifications are disabled, so the call ended."
        CallServiceLoss.MICROPHONE -> "Microphone access was lost, so the call ended."
        CallServiceLoss.NOTIFICATION_FAILED -> "Couldn't show the call notification."
        CallServiceLoss.PROMOTION_REJECTED ->
            "Couldn't keep the call running in the background."
        CallServiceLoss.MONITOR_FAILED ->
            "Couldn't monitor the call notification, so the call ended."
        CallServiceLoss.NOTIFICATION_TIMEOUT ->
            "The call notification didn't appear, so the call ended."
        CallServiceLoss.NOTIFICATION_GONE ->
            "The call notification was removed, so the call ended."
        CallServiceLoss.START_FAILED -> "Couldn't start the call."
        CallServiceLoss.UPDATE_FAILED ->
            "Couldn't update the call notification, so the call ended."
        CallServiceLoss.SERVICE_STOPPED ->
            "The call ended because its background service stopped."
    }
}

/**
 * Leading-edge notification update throttle with a trailing retry hint. The caller conflates by
 * re-reading the latest call state and calling [onDisplay] again after
 * [DisplayUpdateDecision.Schedule.delayMs]. Equal display keys (including audioPaused) never
 * rebuild or repost the notification.
 */
internal class CallNotificationUpdatePolicy(
    private val minIntervalMs: Long = CallServicePolicy.MIN_UPDATE_INTERVAL_MS,
) {
    private var started = false
    private var lastPostedKey: CallNotificationDisplay? = null
    private var lastPostedAtMs = 0L

    fun markPosted(key: CallNotificationDisplay, nowMs: Long) {
        started = true
        lastPostedKey = key
        lastPostedAtMs = nowMs
    }

    fun onDisplay(key: CallNotificationDisplay, nowMs: Long): DisplayUpdateDecision {
        if (!started) {
            markPosted(key, nowMs)
            return DisplayUpdateDecision.PostNow
        }
        if (key == lastPostedKey) return DisplayUpdateDecision.None
        val elapsed = (nowMs - lastPostedAtMs).coerceAtLeast(0L)
        if (elapsed >= minIntervalMs) {
            markPosted(key, nowMs)
            return DisplayUpdateDecision.PostNow
        }
        return DisplayUpdateDecision.Schedule(minIntervalMs - elapsed)
    }
}
