package com.smithofbits.voxsmith.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoundEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoundEffect
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smithofbits.voxsmith.app.AppState
import com.smithofbits.voxsmith.app.VoxViewModel
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Phase

private enum class VoxScreen { Settings, Sessions, Call }

private const val ROUTE_AUTO = "auto"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_SESSIONS = "sessions"
private const val ROUTE_CALL = "call"

private const val PERMISSION_MIC = "microphone"
private const val PERMISSION_NOTIFICATIONS = "notifications"

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun resolveScreen(
    route: String,
    state: AppState,
    call: CallState,
    backgroundPending: Boolean,
): VoxScreen = when {
    !state.saved -> VoxScreen.Settings
    // An active or pending call stays visible after configuration rebinding, independent of route.
    (call.active || backgroundPending) && state.selected != null -> VoxScreen.Call
    route == ROUTE_SETTINGS -> VoxScreen.Settings
    route == ROUTE_CALL && state.selected != null -> VoxScreen.Call
    route == ROUTE_AUTO && state.selected != null -> VoxScreen.Call
    else -> VoxScreen.Sessions
}

/**
 * Root of the single-activity UI. It only renders state and forwards intent:
 * - First run (nothing saved) always lands on Settings; a saved launch defaults to the
 *   Call page when a session is already selected, otherwise to Sessions.
 * - Choosing a session only opens the Call page; recording starts solely from Start call.
 * - The call ends on genuine app background through MainActivity unless Background
 *   conversations is enabled; configuration changes rebind to the same retained call.
 * - RECORD_AUDIO is requested only when Start call is tapped. POST_NOTIFICATIONS is
 *   requested only there too, when Background conversations is enabled.
 * - Settings cannot overlap a live call: entering Settings ends an active call first.
 */
@Composable
fun VoxApp(viewModel: VoxViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val call by viewModel.call.collectAsStateWithLifecycle()
    val routes by viewModel.routes.collectAsStateWithLifecycle()
    val selectedRoute by viewModel.selectedRoute.collectAsStateWithLifecycle()
    val backgroundToken by viewModel.backgroundToken.collectAsStateWithLifecycle()
    val backgroundIssue by viewModel.backgroundIssue.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Only non-sensitive navigation survives recreation; transient permission/start state does not.
    var route by rememberSaveable { mutableStateOf(ROUTE_AUTO) }
    var micDenied by remember { mutableStateOf(false) }
    var permissionStage by remember { mutableStateOf<String?>(null) }
    // The session an in-progress permission/start attempt belongs to, kept until it settles.
    var backgroundAttemptSessionId by remember { mutableStateOf<String?>(null) }

    val isEnding = call.phase == Phase.Ending
    val backgroundPending = backgroundToken != null && !call.active && !isEnding
    val screen = resolveScreen(route, state, call, backgroundPending)
    // Session that produced the currently observed background issue (if any).
    val issueSessionId = remember(backgroundIssue) {
        if (backgroundIssue == null) null else backgroundAttemptSessionId ?: state.selected?.id
    }

    // Keep the screen awake only for calls without a valid background service token.
    val keepScreenOn = call.active && backgroundToken == null
    DisposableEffect(keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    fun isCallTarget(sessionId: String): Boolean {
        val vmState = viewModel.state.value
        val vmCall = viewModel.call.value
        val token = viewModel.backgroundToken.value
        val pending = token != null && !vmCall.active && vmCall.phase != Phase.Ending
        return resolveScreen(route, vmState, vmCall, pending) == VoxScreen.Call &&
            vmState.selected?.id == sessionId &&
            !vmCall.active &&
            vmCall.phase != Phase.Ending &&
            token == null
    }

    fun isHostStarted(): Boolean =
        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun clearStartUi() {
        permissionStage = null
        backgroundAttemptSessionId = null
        if (viewModel.backgroundIssue.value != null) viewModel.dismissBackgroundIssue()
    }

    fun triggerStart(sessionId: String) {
        if (backgroundAttemptSessionId != sessionId || !isCallTarget(sessionId) || !isHostStarted()) {
            if (backgroundAttemptSessionId == sessionId) clearStartUi()
            return
        }
        permissionStage = null
        viewModel.start(hasMic = true)
        val afterCall = viewModel.call.value
        val afterToken = viewModel.backgroundToken.value
        val afterIssue = viewModel.backgroundIssue.value
        if (!afterCall.active && afterToken == null && afterIssue == null) {
            // Synchronous refusal (for example no connected server or session): allow a retry.
            if (backgroundAttemptSessionId == sessionId) backgroundAttemptSessionId = null
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        val requested = backgroundAttemptSessionId
        if (permissionStage == PERMISSION_NOTIFICATIONS && requested != null) {
            permissionStage = null
            if (!isHostStarted() || !isCallTarget(requested)) {
                clearStartUi()
            } else {
                triggerStart(requested)
            }
        }
    }

    fun proceedToStart(sessionId: String) {
        if (backgroundAttemptSessionId != sessionId || !isCallTarget(sessionId) || !isHostStarted()) {
            if (backgroundAttemptSessionId == sessionId) clearStartUi()
            return
        }
        val needsNotifications = viewModel.state.value.backgroundConversations &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsNotifications) {
            permissionStage = PERMISSION_NOTIFICATIONS
            try {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: Exception) {
                permissionStage = null
                // Let the view model validate notification/channel state and surface any issue.
                triggerStart(sessionId)
            }
        } else {
            triggerStart(sessionId)
        }
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requested = backgroundAttemptSessionId
        if (permissionStage == PERMISSION_MIC && requested != null) {
            permissionStage = null
            if (!isHostStarted() || !isCallTarget(requested)) {
                clearStartUi()
            } else if (granted) {
                proceedToStart(requested)
            } else {
                clearStartUi()
                micDenied = true
                // No microphone permission: surface the actionable call error without background work.
                viewModel.start(hasMic = false, foregroundOnly = true)
            }
        }
    }

    val requestStart: () -> Unit = {
        val vmState = viewModel.state.value
        val vmCall = viewModel.call.value
        val token = viewModel.backgroundToken.value
        val pending = token != null && !vmCall.active && vmCall.phase != Phase.Ending
        val session = vmState.selected
        if (session != null && isHostStarted()) {
            val blocked = resolveScreen(route, vmState, vmCall, pending) != VoxScreen.Call ||
                vmCall.active || vmCall.phase == Phase.Ending || token != null ||
                permissionStage != null || backgroundAttemptSessionId != null
            if (!blocked) {
                micDenied = false
                backgroundAttemptSessionId = session.id
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    permissionStage = PERMISSION_MIC
                    try {
                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (_: Exception) {
                        clearStartUi()
                        micDenied = true
                    }
                } else {
                    proceedToStart(session.id)
                }
            }
        }
    }

    fun endCurrentCallIfLive() {
        val vmCall = viewModel.call.value
        val token = viewModel.backgroundToken.value
        val pending = token != null && !vmCall.active && vmCall.phase != Phase.Ending
        if ((vmCall.active || pending) && vmCall.phase != Phase.Ending) {
            viewModel.end()
        }
    }

    // Clear transient start/permission state on genuine backgrounding, not configuration changes.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP &&
                context.findActivity()?.isChangingConfigurations != true
            ) {
                clearStartUi()
                micDenied = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Settle the UI attempt against current view-model state.
    LaunchedEffect(
        call.active,
        backgroundToken,
        backgroundIssue,
        state.selected?.id,
        permissionStage,
        backgroundAttemptSessionId,
    ) {
        val attempt = backgroundAttemptSessionId ?: return@LaunchedEffect
        if (permissionStage != null) return@LaunchedEffect
        val vmCall = viewModel.call.value
        val vmToken = viewModel.backgroundToken.value
        val vmIssue = viewModel.backgroundIssue.value
        when {
            state.selected?.id != attempt -> clearStartUi()
            call.active || vmCall.active -> {
                backgroundAttemptSessionId = null
                if (vmIssue != null) viewModel.dismissBackgroundIssue()
            }
            vmIssue != null -> Unit
            vmToken == null -> backgroundAttemptSessionId = null
        }
    }

    // Never surface a stale background-start issue on another screen, session, or live call.
    LaunchedEffect(backgroundIssue, screen, state.selected?.id, backgroundAttemptSessionId, call.active, call.phase) {
        if (backgroundIssue == null) return@LaunchedEffect
        val attempt = backgroundAttemptSessionId
        val stale = screen != VoxScreen.Call ||
            state.selected == null ||
            issueSessionId == null ||
            issueSessionId != state.selected?.id ||
            (attempt != null && attempt != state.selected?.id) ||
            call.active ||
            call.phase == Phase.Ending
        if (stale) {
            if (attempt != null) clearStartUi() else viewModel.dismissBackgroundIssue()
        }
    }

    // Leaving the call page cancels any unfinished permission/start UI request.
    LaunchedEffect(screen, state.selected?.id) {
        if (screen != VoxScreen.Call) {
            micDenied = false
            if (backgroundAttemptSessionId != null || permissionStage != null) {
                clearStartUi()
            }
        }
    }

    // Backstop for navigation handlers; active calls are forced onto the Call screen above.
    LaunchedEffect(screen, call.active) {
        if (screen == VoxScreen.Settings && call.active) {
            viewModel.end()
        }
    }

    val openAppSettings: () -> Unit = {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
    val openNotificationSettings: () -> Unit = {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isFailure) {
            openAppSettings()
        }
    }

    val callBusy = call.active || isEnding || backgroundPending
    val displayCall = if (backgroundPending) {
        CallState(phase = Phase.Connecting, active = true)
    } else {
        call
    }
    val callOnScreen = displayCall.copy(
        error = if (backgroundPending) null else displayCall.error ?: state.error,
    )
    val permissionNotice = if (micDenied) {
        "Microphone permission was denied. Allow Microphone for Voxsmith in Android settings, then start a new call."
    } else {
        null
    }

    val issueText = backgroundIssue
    val showBackgroundIssue = issueText != null &&
        issueSessionId != null &&
        issueSessionId == state.selected?.id &&
        permissionStage == null &&
        state.selected != null &&
        screen == VoxScreen.Call &&
        !call.active &&
        !isEnding &&
        backgroundToken == null

    when (screen) {
        VoxScreen.Settings -> SettingsScreen(
            saved = state.saved,
            origin = state.origin,
            username = state.username,
            language = state.language,
            rate = state.rate,
            streaming = state.streaming,
            serverVersion = state.version,
            busy = state.busy,
            error = state.error,
            callActive = callBusy,
            onConnect = { origin, username, secret, pair ->
                viewModel.connect(origin, username, secret, pair)
            },
            onSpeech = { language, rate -> viewModel.speech(language, rate) },
            onStreaming = { enabled -> viewModel.streaming(enabled) },
            onForget = {
                clearStartUi()
                viewModel.forget()
            },
            onBack = { route = ROUTE_SESSIONS },
            onBrowseSessions = { route = ROUTE_SESSIONS },
            naturalInterruption = state.naturalInterruption,
            onNaturalInterruption = { enabled -> viewModel.naturalInterruption(enabled) },
            backgroundConversations = state.backgroundConversations,
            onBackgroundConversations = { enabled ->
                if (!callBusy) viewModel.backgroundConversations(enabled)
            },
            automaticMicrophoneMute = state.automaticMicrophoneMute,
            onAutomaticMicrophoneMute = { enabled ->
                if (!callBusy) viewModel.automaticMicrophoneMute(enabled)
            },
            callSoundEffects = state.callSoundEffects,
            onCallSoundEffects = { enabled ->
                if (!callBusy) viewModel.callSoundEffects(enabled)
            },
        )

        VoxScreen.Sessions -> SessionsScreen(
            sessions = state.sessions,
            selected = state.selected,
            busy = state.busy,
            error = state.error,
            more = state.more,
            origin = state.origin,
            username = state.username,
            callActive = callBusy,
            onRefresh = { viewModel.refresh() },
            onLoadMore = { viewModel.loadMore() },
            onSelect = { session ->
                if (!callBusy) {
                    // Opening a session never starts the microphone; that needs Start call.
                    viewModel.select(session)
                    route = ROUTE_CALL
                }
            },
            onOpenSettings = {
                clearStartUi()
                endCurrentCallIfLive()
                route = ROUTE_SETTINGS
            },
            onResumeSelected = {
                if (!callBusy) route = ROUTE_CALL
            },
        )

        VoxScreen.Call -> CallScreen(
            session = state.selected,
            call = callOnScreen,
            routes = routes,
            selectedRoute = selectedRoute,
            origin = state.origin,
            permissionNotice = permissionNotice,
            onBack = {
                clearStartUi()
                endCurrentCallIfLive()
                route = ROUTE_SESSIONS
            },
            onStart = requestStart,
            onEnd = {
                clearStartUi()
                endCurrentCallIfLive()
                route = ROUTE_SESSIONS
            },
            onToggleMute = {
                val current = viewModel.call.value
                if (current.active && !current.audioPaused) viewModel.toggleMute()
            },
            onStopSpeaking = {
                if (viewModel.call.value.active) viewModel.stopSpeaking()
            },
            onRoute = { id ->
                val current = viewModel.call.value
                if (current.active && !current.audioPaused) viewModel.route(id)
            },
            onReply = { request, answer ->
                val current = viewModel.call.value
                if (current.active && !current.audioPaused) viewModel.reply(request, answer)
            },
            onOpenAppSettings = openAppSettings,
            onResumeAudio = {
                val current = viewModel.call.value
                if (current.active && current.audioPaused) viewModel.resumeAudio()
            },
            pendingStart = backgroundPending,
            callSoundEffects = state.callSoundEffects,
        )
    }

    if (showBackgroundIssue) {
        SoundEffectOnInteraction(enabled = state.callSoundEffects) {
            val callSound = LocalSoundEffect.current
            BackgroundCallIssueDialog(
                issue = issueText,
                onForegroundOnly = {
                    val targetId = viewModel.state.value.selected?.id
                    val sameTarget = targetId != null &&
                        issueSessionId == targetId &&
                        viewModel.backgroundIssue.value == issueText &&
                        isCallTarget(targetId) &&
                        permissionStage == null &&
                        isHostStarted()
                    val hasMic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    clearStartUi()
                    if (sameTarget) {
                        micDenied = !hasMic
                        // The view model validates microphone readiness and reports any error.
                        viewModel.start(hasMic = hasMic, foregroundOnly = true)
                    }
                },
                onOpenSettings = {
                    clearStartUi()
                    openNotificationSettings()
                },
                onCancel = { clearStartUi() },
                callSound = callSound,
            )
        }
    }
}

@Composable
internal fun BackgroundCallIssueDialog(
    issue: String,
    onForegroundOnly: () -> Unit,
    onOpenSettings: () -> Unit,
    onCancel: () -> Unit,
    callSound: SoundEffect = LocalSoundEffect.current,
) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = cs.surfaceContainerHigh,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                "Background call unavailable",
                style = MaterialTheme.typography.headlineSmall,
                color = cs.onSurface,
            )
        },
        text = {
            Text(
                "$issue\n\nForeground only ends the call when you leave Voxsmith or lock the phone.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        },
        confirmButton = {
            CompositionLocalProvider(LocalSoundEffect provides callSound) {
                TextButton(onClick = onForegroundOnly) {
                    Text("Foreground only", style = MaterialTheme.typography.labelLarge)
                }
            }
        },
        dismissButton = {
            CompositionLocalProvider(LocalSoundEffect provides callSound) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onOpenSettings) {
                        Text("Settings", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                    }
                    TextButton(onClick = onCancel) {
                        Text("Cancel", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                    }
                }
            }
        },
    )
}
