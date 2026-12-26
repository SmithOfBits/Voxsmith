package com.smithofbits.voxsmith.app

import android.Manifest
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import androidx.core.net.toUri
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.R
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Phase

internal enum class CallControl { MUTE, UNMUTE, END }

/**
 * Immutable presentation snapshot with structural equality so the service can coalesce
 * unchanged call states without rebuilding the notification. It contains no transcript,
 * request content, error detail, session metadata, token, or other sensitive data.
 */
internal data class CallNotificationDisplay(
    val visible: Boolean = false,
    val title: String = "",
    val status: String = "",
    val muted: Boolean = false,
    val audioPaused: Boolean = false,
    val actionRequired: Boolean = false,
    val generation: Long = 0L,
)

internal data class CallControlRequest(
    val token: String,
    val control: CallControl,
    val generation: Long,
)

internal object CallNotification {
    const val ID: Int = 4100
    const val CHANNEL_ID: String = "voxsmith_call"

    internal const val ACTION_CONTROL = "com.smithofbits.voxsmith.action.CALL_CONTROL"
    internal const val EXTRA_TOKEN = "com.smithofbits.voxsmith.extra.CALL_TOKEN"
    internal const val EXTRA_CONTROL = "com.smithofbits.voxsmith.extra.CALL_CONTROL"
    internal const val EXTRA_GENERATION = "com.smithofbits.voxsmith.extra.CALL_GENERATION"
    internal const val CONTROL_MUTE = "mute"
    internal const val CONTROL_UNMUTE = "unmute"
    internal const val CONTROL_END = "end"
    internal const val CONTROL_DISMISS = "dismiss"

    private const val TITLE = "Voxsmith call"
    private const val CHANNEL_NAME = "Active call"
    private const val CHANNEL_DESCRIPTION = "Ongoing call status and controls"
    private const val LABEL_MUTE = "Mute"
    private const val LABEL_UNMUTE = "Unmute"
    private const val LABEL_END = "End"
    private const val LABEL_OPEN_APP = "Open app"

    private const val REQUEST_OPEN_APP = 4100
    private const val REQUEST_MUTE = 4101
    private const val REQUEST_UNMUTE = 4102
    private const val REQUEST_END = 4103
    private const val REQUEST_DISMISS = 4104

    /**
     * Notification controls are usable only when the runtime permission is explicitly granted,
     * the app is enabled, notifications are enabled for the app, and the channel (including its
     * group, when present) is not blocked. The channel is created only when missing and only
     * when the explicit enabled start passes [create] as true.
     */
    fun available(context: Context, create: Boolean = false): Boolean {
        val app = context.applicationContext ?: context
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val info = try {
            app.packageManager.getApplicationInfo(app.packageName, 0)
        } catch (_: Exception) {
            return false
        }
        if (!info.enabled) return false
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false

        val existing = manager.getNotificationChannel(CHANNEL_ID)
        val channel = if (existing != null) {
            existing
        } else {
            if (!create) return false
            manager.createNotificationChannel(newChannel())
            manager.getNotificationChannel(CHANNEL_ID) ?: return false
        }
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        val groupId = channel.group
        if (groupId != null) {
            val group = manager.getNotificationChannelGroup(groupId) ?: return false
            if (group.isBlocked) return false
        }
        return true
    }

    fun build(context: Context, token: String, state: CallState): Notification {
        val app = context.applicationContext ?: context
        val view = display(state)
        val generation = state.muteRevision

        val openApp = openAppPendingIntent(app)
        val builder = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(Icon.createWithResource(app, R.drawable.ic_call_status))
            .setContentTitle(view.title.ifEmpty { TITLE })
            .setContentText(view.status.ifEmpty { "Call" })
            .setContentIntent(openApp)
            .setDeleteIntent(
                controlPendingIntent(app, token, generation, CONTROL_DISMISS)
            )
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setColor(app.getColor(R.color.voxsmith_orange))
            .addExtras(
                Bundle().apply {
                    putString(EXTRA_TOKEN, token)
                    putLong(EXTRA_GENERATION, generation)
                }
            )

        if (state.audioPaused) {
            builder.addAction(
                notificationAction(app, LABEL_OPEN_APP, openApp, authenticationRequired = false)
            )
        } else if (state.muted) {
            builder.addAction(
                notificationAction(
                    app,
                    LABEL_UNMUTE,
                    controlPendingIntent(app, token, generation, CONTROL_UNMUTE),
                    authenticationRequired = true,
                )
            )
        } else {
            builder.addAction(
                notificationAction(
                    app,
                    LABEL_MUTE,
                    controlPendingIntent(app, token, generation, CONTROL_MUTE),
                    authenticationRequired = false,
                )
            )
        }
        builder.addAction(
            notificationAction(
                app,
                LABEL_END,
                controlPendingIntent(app, token, generation, CONTROL_END),
                authenticationRequired = false,
            )
        )
        return builder.build()
    }

    fun display(state: CallState): CallNotificationDisplay {
        if (!state.active) return CallNotificationDisplay()
        return CallNotificationDisplay(
            visible = true,
            title = TITLE,
            status = statusText(state),
            muted = state.muted,
            audioPaused = state.audioPaused,
            actionRequired = state.request != null,
            generation = state.muteRevision,
        )
    }

    /**
     * True when the currently active notification has [ID] and carries the exact per-call
     * token. Revision matching is checked only for sensitive unmute/mute actions.
     */
    fun posted(context: Context, token: String): Boolean {
        if (token.isBlank()) return false
        return activeNotificationMatches(context, token, expectedGeneration = null)
    }

    internal fun newChannel(): NotificationChannel =
        NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
            description = CHANNEL_DESCRIPTION
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            enableLights(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

    internal fun controlFor(raw: String?): CallControl? = when (raw) {
        CONTROL_MUTE -> CallControl.MUTE
        CONTROL_UNMUTE -> CallControl.UNMUTE
        CONTROL_END, CONTROL_DISMISS -> CallControl.END
        else -> null
    }

    internal fun parseControl(
        action: String?,
        token: String?,
        controlName: String?,
        generation: Long,
    ): CallControlRequest? {
        if (action != ACTION_CONTROL) return null
        if (token.isNullOrBlank()) return null
        if (generation < 0L) return null
        val control = controlFor(controlName) ?: return null
        return CallControlRequest(token = token, control = control, generation = generation)
    }

    internal fun parseControlIntent(intent: Intent?): CallControlRequest? {
        if (intent == null) return null
        return try {
            parseControl(
                action = intent.action,
                token = intent.getStringExtra(EXTRA_TOKEN),
                controlName = intent.getStringExtra(EXTRA_CONTROL),
                generation = intent.getLongExtra(EXTRA_GENERATION, 0L),
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun unmuteAllowed(
        keyguardLocked: Boolean,
        interactive: Boolean,
        micPermissionGranted: Boolean,
        micOpAllowed: Boolean,
        microphoneMuted: Boolean,
        actionCurrent: Boolean,
    ): Boolean = !keyguardLocked &&
        interactive &&
        micPermissionGranted &&
        micOpAllowed &&
        !microphoneMuted &&
        actionCurrent

    internal fun unmuteStateMatches(
        state: CallState,
        sameToken: Boolean,
        generation: Long,
    ): Boolean = sameToken &&
        state.active &&
        state.muted &&
        !state.audioPaused &&
        state.muteRevision == generation

    internal fun muteStateMatches(
        state: CallState,
        sameToken: Boolean,
        generation: Long,
    ): Boolean = sameToken && if (!state.active) {
        generation == 0L
    } else {
        !state.audioPaused && state.muteRevision == generation
    }

    internal fun muteRequestAllowed(
        state: CallState,
        sameToken: Boolean,
        generation: Long,
        notificationPosted: Boolean,
    ): Boolean = notificationPosted && muteStateMatches(state, sameToken, generation)

    internal fun canDeliverUnmute(context: Context, token: String, generation: Long): Boolean {
        if (token.isBlank()) return false
        val owner = VoxOwners.current ?: return false
        val state = owner.call.value
        if (!unmuteStateMatches(state, owner.backgroundToken.value == token, generation)) return false
        val app = context.applicationContext ?: context
        val keyguard = app.getSystemService(KeyguardManager::class.java) ?: return false
        val power = app.getSystemService(PowerManager::class.java) ?: return false
        val micPermission = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val appOps = app.getSystemService(AppOpsManager::class.java)
        val mode = try {
            appOps?.checkOpNoThrow(
                AppOpsManager.OPSTR_RECORD_AUDIO,
                Process.myUid(),
                app.packageName,
            )
        } catch (_: Exception) {
            null
        }
        val micOpAllowed = mode != null &&
            mode != AppOpsManager.MODE_IGNORED &&
            mode != AppOpsManager.MODE_ERRORED
        val microphoneMuted = try {
            val audio = app.getSystemService(AudioManager::class.java) ?: return false
            audio.isMicrophoneMute
        } catch (_: Exception) {
            true
        }
        return unmuteAllowed(
            keyguardLocked = keyguard.isKeyguardLocked || keyguard.isDeviceLocked,
            interactive = power.isInteractive,
            micPermissionGranted = micPermission,
            micOpAllowed = micOpAllowed,
            microphoneMuted = microphoneMuted,
            actionCurrent = notificationPosted(app, token, generation),
        )
    }

    internal fun canDeliverMute(context: Context, token: String, generation: Long): Boolean {
        if (token.isBlank()) return false
        val owner = VoxOwners.current ?: return false
        return muteRequestAllowed(
            state = owner.call.value,
            sameToken = owner.backgroundToken.value == token,
            generation = generation,
            notificationPosted = notificationPosted(context, token, generation),
        )
    }

    internal fun openAppIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

    internal fun notificationPosted(context: Context, token: String, generation: Long): Boolean {
        if (token.isBlank() || generation < 0L) return false
        return activeNotificationMatches(context, token, expectedGeneration = generation)
    }

    private fun activeNotificationMatches(
        context: Context,
        token: String,
        expectedGeneration: Long?,
    ): Boolean {
        if (token.isBlank()) return false
        val app = context.applicationContext ?: context
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        val active = try {
            manager.activeNotifications
        } catch (_: Exception) {
            return false
        }
        for (sbn in active) {
            if (sbn.id != ID) continue
            val extras = sbn.notification.extras ?: continue
            if (extras.getString(EXTRA_TOKEN) != token) continue
            if (expectedGeneration == null) return true
            if (extras.getLong(EXTRA_GENERATION, Long.MIN_VALUE) == expectedGeneration) {
                return true
            }
        }
        return false
    }

    private fun openAppPendingIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            openAppIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun controlPendingIntent(
        context: Context,
        token: String,
        generation: Long,
        controlName: String,
    ): PendingIntent {
        val intent = Intent(context, CallControlReceiver::class.java).apply {
            action = ACTION_CONTROL
            data = "voxsmith://call-control/${Uri.encode(token)}/$generation/$controlName".toUri()
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_CONTROL, controlName)
            putExtra(EXTRA_GENERATION, generation)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeFor(controlName),
            intent,
            PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun requestCodeFor(controlName: String): Int = when (controlName) {
        CONTROL_MUTE -> REQUEST_MUTE
        CONTROL_UNMUTE -> REQUEST_UNMUTE
        CONTROL_END -> REQUEST_END
        CONTROL_DISMISS -> REQUEST_DISMISS
        else -> REQUEST_END
    }

    private fun notificationAction(
        context: Context,
        title: String,
        pendingIntent: PendingIntent,
        authenticationRequired: Boolean,
    ): Notification.Action {
        val builder = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_call_status),
            title,
            pendingIntent,
        )
        if (authenticationRequired) builder.setAuthenticationRequired(true)
        return builder.build()
    }

    private fun statusText(state: CallState): String {
        val phaseLabel = when (state.phase) {
            Phase.Ready -> "Call active"
            Phase.Connecting -> "Connecting…"
            Phase.Listening -> "Listening"
            Phase.Transcribing -> "Transcribing"
            Phase.Waiting -> "Waiting for reply"
            Phase.Speaking -> "Speaking"
            Phase.Muted -> "Muted"
            Phase.Reconnecting -> "Reconnecting…"
            Phase.Error -> "Call error"
            Phase.Ending -> "Ending"
        }
        val parts = ArrayList<String>(4)
        parts += phaseLabel
        if (state.audioPaused) parts += "Audio paused"
        if (state.request != null) parts += "Action required"
        if (state.muted && phaseLabel != "Muted") parts += "Muted"
        return parts.joinToString(" · ")
    }
}

/**
 * Unexported receiver for notification controls. It only validates the explicit control
 * request and delegates to the already-owned call; it never starts a service, creates a
 * ViewModel, or logs caller data.
 */
class CallControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val app = (context?.applicationContext ?: context) ?: return
        val request = CallNotification.parseControlIntent(intent) ?: return
        when (request.control) {
            CallControl.UNMUTE -> {
                if (!CallNotification.canDeliverUnmute(app, request.token, request.generation)) {
                    return
                }
            }
            CallControl.MUTE -> {
                if (!CallNotification.canDeliverMute(app, request.token, request.generation)) {
                    return
                }
            }
            CallControl.END -> Unit
        }
        val generation = if (request.control == CallControl.END) null else request.generation
        VoxOwners.current?.control(request.token, request.control, generation)
    }
}
