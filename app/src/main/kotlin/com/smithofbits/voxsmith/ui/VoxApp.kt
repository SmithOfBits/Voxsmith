package com.smithofbits.voxsmith.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smithofbits.voxsmith.app.VoxViewModel
import com.smithofbits.voxsmith.core.Phase

private enum class VoxScreen { Settings, Sessions, Call }

private const val ROUTE_AUTO = "auto"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_SESSIONS = "sessions"
private const val ROUTE_CALL = "call"

/**
 * Root of the single-activity UI. It only renders state and forwards intent:
 * - First run (nothing saved) always lands on Settings; a saved launch defaults to the
 *   Call page when a session is already selected, otherwise to Sessions.
 * - Choosing a session only opens the Call page; recording starts solely from Start call.
 * - The call ends on Activity ON_STOP (home, lock, another app); the screen stays on while
 *   a call is active. RECORD_AUDIO is requested only when Start call is tapped.
 * - Settings cannot overlap a live call: entering Settings ends an active call first.
 */
@Composable
fun VoxApp(viewModel: VoxViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val call by viewModel.call.collectAsStateWithLifecycle()
    val routes by viewModel.routes.collectAsStateWithLifecycle()
    val selectedRoute by viewModel.selectedRoute.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var route by rememberSaveable { mutableStateOf(ROUTE_AUTO) }
    var micDenied by remember { mutableStateOf(false) }
    // Session id a RECORD_AUDIO request was launched for; cleared as soon as its result arrives.
    var micRequestFor by remember { mutableStateOf<String?>(null) }

    // Foreground-only: any stop (home, lock, another app) unconditionally ends an active call.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                viewModel.end()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(call.active) {
        view.keepScreenOn = call.active
        onDispose { view.keepScreenOn = false }
    }

    val screen = when {
        !state.saved -> VoxScreen.Settings
        route == ROUTE_SETTINGS -> VoxScreen.Settings
        route == ROUTE_CALL && state.selected != null -> VoxScreen.Call
        route == ROUTE_AUTO && state.selected != null -> VoxScreen.Call
        else -> VoxScreen.Sessions
    }

    // A denied-microphone notice belongs to the call page and attempt that produced it.
    LaunchedEffect(call.active, screen) {
        if (!call.active) micDenied = false
    }

    // Settings must never overlap a live call; backstop for the navigation handlers.
    LaunchedEffect(screen, call.active) {
        if (screen == VoxScreen.Settings && call.active) {
            viewModel.end()
        }
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requestedFor = micRequestFor
        micRequestFor = null
        // Ignore a result that no longer belongs to the armed call page/session.
        if (requestedFor != null && !call.active && screen == VoxScreen.Call && state.selected?.id == requestedFor) {
            micDenied = !granted
            viewModel.start(granted)
        }
    }
    val requestStart: () -> Unit = {
        val session = state.selected
        if (screen == VoxScreen.Call && !call.active && session != null) {
            micDenied = false
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                micRequestFor = null
                viewModel.start(true)
            } else {
                micRequestFor = session.id
                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    val openAppSettings: () -> Unit = {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    val callBusy = call.active || call.phase == Phase.Ending
    val permissionNotice = if (micDenied) {
        "Microphone permission was denied. Allow Microphone for Voxsmith in Android settings, then start a new call."
    } else {
        null
    }
    // The Call page also surfaces app-level failures (auto-connect, routing, speech, preferences).
    val callOnScreen = call.copy(error = call.error ?: state.error)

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
            onForget = { viewModel.forget() },
            onBack = { route = ROUTE_SESSIONS },
            onBrowseSessions = { route = ROUTE_SESSIONS },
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
                if (call.active) viewModel.end()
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
                if (call.active && call.phase != Phase.Ending) viewModel.end()
                route = ROUTE_SESSIONS
            },
            onStart = requestStart,
            onEnd = {
                if (call.active && call.phase != Phase.Ending) viewModel.end()
                route = ROUTE_SESSIONS
            },
            onToggleMute = { viewModel.toggleMute() },
            onStopSpeaking = { viewModel.stopSpeaking() },
            onRoute = { id -> viewModel.route(id) },
            onReply = { request, answer -> viewModel.reply(request, answer) },
            onOpenAppSettings = openAppSettings,
        )
    }
}
