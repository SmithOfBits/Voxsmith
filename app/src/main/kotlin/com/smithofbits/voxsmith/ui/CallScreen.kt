package com.smithofbits.voxsmith.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoundEffect
import androidx.compose.ui.platform.SoundEffect
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.InterruptionDiagnostics
import com.smithofbits.voxsmith.core.MicrophoneReason
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.network.Session

private const val CUSTOM_CHOICE = "__voxsmith_custom_answer__"

/**
 * Dedicated call page. It shows the selected session's title, an explicit phase/connection
 * card, any call error, and a thumb-reachable dock (mute, end, stop speaking, audio route).
 * Permission and question cards never reply on their own: every answer is an explicit tap.
 * Transcripts are rendered only from in-memory [CallState]; nothing here persists them.
 */
@Composable
fun CallScreen(
    session: Session?,
    call: CallState,
    routes: List<Route>,
    selectedRoute: Int?,
    origin: String,
    permissionNotice: String?,
    onBack: () -> Unit,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onToggleMute: () -> Unit,
    onStopSpeaking: () -> Unit,
    onRoute: (Int) -> Unit,
    onReply: (Request, String) -> Unit,
    onOpenAppSettings: () -> Unit,
    onResumeAudio: () -> Unit = {},
    pendingStart: Boolean = false,
    callSoundEffects: Boolean = call.microphone.callSoundEffects,
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val scrollState = rememberScrollState()
    val active = call.active
    val ending = call.phase == Phase.Ending
    val audioPaused = active && call.audioPaused && !ending
    val request = call.request
    val showRequest = active && request != null && !ending
    val recognitionFailure = !active && call.phase == Phase.Error &&
        call.microphone.lastTransition == MicrophoneReason.FAILURE
    val diagnosticsAccessible = !pendingStart && (active || recognitionFailure)
    val soundEffectsEnabled = if (active && !pendingStart) {
        call.microphone.callSoundEffects
    } else {
        callSoundEffects
    }
    var requestTopPx by remember { mutableIntStateOf(0) }
    var diagnosticsExpanded by rememberSaveable(active) { mutableStateOf(false) }
    val lastLine = call.transcript.lastOrNull()

    // Concise top-bar status; "Reply needed" takes priority over the underlying phase.
    val topBarStatus = when {
        !active -> "CALL"
        request != null -> "Reply needed"
        audioPaused -> "Paused"
        call.muted -> "Muted"
        else -> when (call.phase) {
            Phase.Ready -> "In call"
            Phase.Connecting -> "Connecting…"
            Phase.Listening -> "Listening"
            Phase.Transcribing -> "Transcribing…"
            Phase.Waiting -> "Waiting"
            Phase.Speaking -> "Speaking"
            Phase.Muted -> "Muted"
            Phase.Reconnecting -> "Reconnecting…"
            Phase.Error -> "Call error"
            Phase.Ending -> "Ending…"
        }
    }

    BackHandler(onBack = onBack)

    // Reveal each newly arrived request card without re-scrolling on ordinary transcript growth.
    LaunchedEffect(request?.id, active) {
        if (active && request != null) {
            withFrameNanos { }
            withFrameNanos { }
            val lead = with(density) { 8.dp.roundToPx() }
            scrollState.animateScrollTo((requestTopPx - lead).coerceAtLeast(0))
        }
    }

    // Follow the newest line, including after the transcript hits its 100-line bound (size stops changing).
    LaunchedEffect(call.transcript.size, lastLine, request?.id, active, ending) {
        if (active && request == null && lastLine != null) {
            withFrameNanos { }
            withFrameNanos { }
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    val host = origin.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .trimEnd('/')
        .ifBlank { "your server" }
    val title = session?.title?.takeIf { it.isNotBlank() }
        ?: if (session == null) "No session selected" else "Untitled session"

    SoundEffectOnInteraction(enabled = soundEffectsEnabled) {
        val callSound = LocalSoundEffect.current
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(cs.background),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                // Top bar: back always works; back ends an active call in the app root.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VoxIconButton(
                        glyph = Glyph.Back,
                        contentDescription = when {
                            pendingStart -> "Cancel connecting call"
                            active -> "End call and go back"
                            else -> "Back to sessions"
                        },
                        onClick = onBack,
                        tint = cs.onSurface,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = topBarStatus,
                        style = if (active) {
                            MaterialTheme.typography.labelMedium
                        } else {
                            MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.6.sp)
                        },
                        color = if (active) cs.onSurface else cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (diagnosticsAccessible) {
                        Spacer(Modifier.width(4.dp))
                        PlaybackDiagnosticsButton(
                            diagnostics = call.diagnostics,
                            expanded = diagnosticsExpanded,
                            onClick = { diagnosticsExpanded = true },
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    VoxMark(size = 26.dp)
                    Spacer(Modifier.width(12.dp))
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 20.dp),
                ) {
                    Spacer(Modifier.height(6.dp))
                    Text(title, style = MaterialTheme.typography.headlineMedium, color = cs.onBackground)
                    if (session != null) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            VoxIcon(Glyph.Folder, null, size = 15.dp, tint = cs.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = session.directory.ifBlank { "No directory" },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                ),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Project ${session.projectId.ifBlank { "—" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(Modifier.height(18.dp))
                    CallStatusCard(call = call, host = host)
                    if (audioPaused) {
                        Spacer(Modifier.height(10.dp))
                        VoxPrimaryButton(
                            text = "Resume audio",
                            onClick = onResumeAudio,
                            glyph = Glyph.Speaker,
                            minHeight = 52.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (call.error != null) {
                        Spacer(Modifier.height(12.dp))
                        VoxBanner(
                            tone = BannerTone.Error,
                            title = if (call.active || call.phase == Phase.Error) "Call problem" else "Something went wrong",
                            message = call.error,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (permissionNotice != null) {
                        Spacer(Modifier.height(12.dp))
                        VoxBanner(
                            tone = BannerTone.Warning,
                            title = "Microphone access needed",
                            message = permissionNotice,
                            actionLabel = "Open Android settings",
                            onAction = onOpenAppSettings,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    when {
                        session == null -> {
                            Spacer(Modifier.height(18.dp))
                            Text(
                                text = "Go back and choose a session before starting a call.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                            )
                        }

                        active -> {
                            if (showRequest) {
                                Spacer(Modifier.height(14.dp))
                                RequestPanel(
                                    request = request,
                                    replying = call.replying,
                                    audioPaused = audioPaused,
                                    onReply = onReply,
                                    modifier = Modifier.onGloballyPositioned { coordinates ->
                                        requestTopPx = coordinates.positionInParent().y.toInt()
                                    },
                                )
                            }
                            Spacer(Modifier.height(20.dp))
                            TranscriptBlock(call = call, hasRequest = showRequest)
                        }

                        else -> {
                            Spacer(Modifier.height(18.dp))
                            CallIntroCard()
                        }
                    }

                    Spacer(Modifier.height(24.dp))
                }

                CallDock(
                    active = active,
                    ending = ending,
                    muted = call.muted,
                    interruption = call.interruption,
                    phase = call.phase,
                    audioPaused = audioPaused,
                    pendingStart = pendingStart,
                    canStopSpeaking = call.canStopSpeaking,
                    hasSession = session != null,
                    routes = routes,
                    selectedRoute = selectedRoute,
                    onStart = onStart,
                    onEnd = onEnd,
                    onToggleMute = onToggleMute,
                    onStopSpeaking = onStopSpeaking,
                    onRoute = onRoute,
                    callSound = callSound,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (diagnosticsAccessible && diagnosticsExpanded) {
                PlaybackDiagnosticsDialog(
                    call = call,
                    onDismiss = { diagnosticsExpanded = false },
                    callSound = callSound,
                )
            }
        }
    }
}

private data class StatusSpec(
    val title: String,
    val subtitle: String,
    val accent: Color,
    val pulse: Boolean,
)

@Composable
private fun CallStatusCard(call: CallState, host: String) {
    val cs = MaterialTheme.colorScheme
    val vx = VoxTheme.colors
    val phase = call.phase
    val active = call.active
    val paused = active && call.audioPaused && phase != Phase.Ending

    val spec = if (paused) {
        StatusSpec(
            title = "Paused",
            subtitle = if (call.muted) {
                "Call audio is paused. Microphone is muted. Tap Resume audio to continue."
            } else {
                "Call audio is paused. Tap Resume audio to continue."
            },
            accent = vx.warning,
            pulse = false,
        )
    } else {
        when (phase) {
            Phase.Ready -> if (active) {
                StatusSpec("Call open", "Connected to $host. Speak when you're ready.", vx.success, true)
            } else {
                StatusSpec("Ready when you are", "No active call. Start whenever you're ready.", cs.onSurfaceVariant, false)
            }

            Phase.Connecting -> StatusSpec(
                title = "Connecting…",
                subtitle = "Checking the session and preparing offline voices on this device.",
                accent = cs.primary,
                pulse = true,
            )

            Phase.Listening -> StatusSpec(
                title = "Listening",
                subtitle = "Connected · speak, then pause to send.",
                accent = vx.success,
                pulse = true,
            )

            Phase.Transcribing -> StatusSpec(
                title = "Transcribing…",
                subtitle = "Connected · turning your speech into text.",
                accent = cs.primary,
                pulse = true,
            )

            Phase.Waiting -> if (active && call.request != null) {
                StatusSpec(
                    title = "Waiting for your answer",
                    subtitle = "Connected · review the request below.",
                    accent = cs.primary,
                    pulse = true,
                )
            } else {
                StatusSpec(
                    title = "Waiting",
                    subtitle = "Connected · the agent is working or waiting for your next input.",
                    accent = vx.warning,
                    pulse = true,
                )
            }

            Phase.Speaking -> StatusSpec(
                title = "Speaking",
                subtitle = "Connected · playing the reply aloud.",
                accent = cs.primary,
                pulse = true,
            )

            Phase.Muted -> StatusSpec(
                title = "Muted",
                subtitle = if (active) "Microphone is muted. The call stays connected." else "Microphone is muted.",
                accent = cs.onSurfaceVariant,
                pulse = false,
            )

            Phase.Reconnecting -> StatusSpec(
                title = "Reconnecting…",
                subtitle = "Connection interrupted. Reconnecting to $host and resyncing.",
                accent = vx.warning,
                pulse = true,
            )

            Phase.Error -> StatusSpec(
                title = "Call problem",
                subtitle = "The previous call ended. Check the message below, then start a new call.",
                accent = cs.error,
                pulse = false,
            )

            Phase.Ending -> StatusSpec(
                title = "Ending call…",
                subtitle = "Closing the call and clearing the transcript.",
                accent = cs.onSurfaceVariant,
                pulse = false,
            )
        }
    }

    val badgeText: String
    val badgeContainer: Color
    val badgeContent: Color
    when {
        !active -> {
            badgeText = when (phase) {
                Phase.Error -> "Ended"
                Phase.Ending -> "Closing"
                else -> "Idle"
            }
            badgeContainer = cs.surfaceContainerHigh
            badgeContent = cs.onSurfaceVariant
        }

        paused -> {
            badgeText = "Paused"
            badgeContainer = vx.warningContainer
            badgeContent = vx.onWarningContainer
        }

        phase == Phase.Reconnecting -> {
            badgeText = "Interrupted"
            badgeContainer = vx.warningContainer
            badgeContent = vx.onWarningContainer
        }

        phase == Phase.Connecting -> {
            badgeText = "Connecting"
            badgeContainer = cs.primaryContainer
            badgeContent = cs.onPrimaryContainer
        }

        phase == Phase.Ending -> {
            badgeText = "Closing"
            badgeContainer = cs.surfaceContainerHigh
            badgeContent = cs.onSurfaceVariant
        }

        else -> {
            badgeText = "Live"
            badgeContainer = vx.successContainer
            badgeContent = vx.onSuccessContainer
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.75f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusIndicator(accent = spec.accent, pulse = spec.pulse && active)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = spec.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(spec.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            Surface(shape = RoundedCornerShape(50), color = badgeContainer) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = badgeContent,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusIndicator(accent: Color, pulse: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(16.dp), contentAlignment = Alignment.Center) {
        if (pulse) {
            val transition = rememberInfiniteTransition(label = "statusPulse")
            val haloAlpha by transition.animateFloat(
                initialValue = 0.16f,
                targetValue = 0.52f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 950),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "statusPulseAlpha",
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(CircleShape)
                    .background(accent.copy(alpha = haloAlpha)),
            )
        }
        Box(Modifier.size(9.dp).clip(CircleShape).background(accent))
    }
}

@Composable
private fun CallIntroCard() {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.75f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
        ) {
            Text("Before you start", style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
            Spacer(Modifier.height(12.dp))
            IntroRow(Glyph.Mic, "Tap Start call to talk. Speech is transcribed on this device and sent to your session as text.")
            Spacer(Modifier.height(12.dp))
            IntroRow(Glyph.Shield, "Permissions and questions wait for your explicit choice. Nothing is approved or answered automatically.")
            Spacer(Modifier.height(12.dp))
            IntroRow(Glyph.Lock, "The transcript lives in memory only and clears when the call ends.")
            Spacer(Modifier.height(12.dp))
            IntroRow(Glyph.Info, "Calls end when Voxsmith leaves the foreground or the screen locks unless Background conversations is enabled; if enabled, the microphone may remain active until you mute or end the call.")
        }
    }
}

@Composable
private fun IntroRow(glyph: Glyph, text: String) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        VoxIcon(glyph, null, size = 18.dp, tint = cs.primary, modifier = Modifier.padding(top = 2.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TranscriptBlock(call: CallState, hasRequest: Boolean) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("Transcript", color = cs.onSurfaceVariant, modifier = Modifier.weight(1f))
            VoxIcon(Glyph.Lock, null, size = 12.dp, tint = cs.onSurfaceVariant)
            Spacer(Modifier.width(4.dp))
            Text("In memory only", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
        Spacer(Modifier.height(10.dp))
        if (call.transcript.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = cs.surfaceContainerLow,
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.7f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusIndicator(
                        accent = if (call.audioPaused) VoxTheme.colors.warning else cs.primary,
                        pulse = !call.audioPaused && (call.phase == Phase.Listening || call.phase == Phase.Transcribing),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = if (call.audioPaused && call.phase != Phase.Ending) {
                            "Audio is paused. Tap Resume audio to continue."
                        } else when (call.phase) {
                            Phase.Connecting -> "Setting up the call…"
                            Phase.Listening -> "Listening… speak when you're ready."
                            Phase.Transcribing -> "Transcribing your speech…"
                            Phase.Waiting -> if (hasRequest) "Answer the request above to continue." else "Waiting for the agent…"
                            Phase.Speaking -> "The reply will appear here as it is spoken."
                            Phase.Muted -> "Muted. Unmute to continue listening."
                            Phase.Reconnecting -> "Reconnecting…"
                            Phase.Ending -> "Clearing the transcript…"
                            else -> "No transcript yet."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    call.transcript.forEach { line ->
                        val isUser = line.user
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                        ) {
                            Text(
                                text = if (isUser) "You" else "Agent",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp),
                            )
                            Spacer(Modifier.height(4.dp))
                            Surface(
                                shape = if (isUser) {
                                    RoundedCornerShape(
                                        topStart = 18.dp,
                                        topEnd = 18.dp,
                                        bottomStart = 18.dp,
                                        bottomEnd = 6.dp,
                                    )
                                } else {
                                    RoundedCornerShape(
                                        topStart = 18.dp,
                                        topEnd = 18.dp,
                                        bottomStart = 6.dp,
                                        bottomEnd = 18.dp,
                                    )
                                },
                                color = if (isUser) cs.primaryContainer else cs.surfaceContainerLow,
                                border = if (isUser) null else BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.75f)),
                            ) {
                                Text(
                                    text = line.text,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (isUser) cs.onPrimaryContainer else cs.onSurface,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RequestPanel(
    request: Request,
    replying: Boolean,
    audioPaused: Boolean,
    onReply: (Request, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current

    val kindLabel: String
    val kindSubtitle: String
    val kindGlyph: Glyph
    when (request.kind) {
        RequestKind.PERMISSION -> {
            kindLabel = "PERMISSION REQUEST"
            kindSubtitle = "Nothing runs until you choose."
            kindGlyph = Glyph.Shield
        }

        RequestKind.QUESTION -> {
            kindLabel = "QUESTION"
            kindSubtitle = when {
                request.options.isNotEmpty() && request.custom -> "Pick an option or write your own answer."
                request.options.isNotEmpty() -> "Pick an option to continue."
                request.custom -> "Write your answer below."
                else -> "No answer options were provided."
            }
            kindGlyph = Glyph.Question
        }

        RequestKind.EXTERNAL -> {
            kindLabel = "EXTERNAL REQUEST"
            kindSubtitle = "Complete this step outside Voxsmith."
            kindGlyph = Glyph.External
        }
    }

    var customText by remember(request.id) { mutableStateOf("") }
    // Only the pressed control is remembered, so its spinner can show while core `replying` is true.
    var choice by remember(request.id) { mutableStateOf<String?>(null) }

    // Core `replying` is the only spinner lock; audioPaused also disables actions without spinning.
    val controlsLocked = replying || audioPaused
    val pendingChoice = if (replying) choice else null

    fun submit(choiceKey: String, answer: String) {
        if (controlsLocked) return
        choice = choiceKey
        focusManager.clearFocus()
        onReply(request, answer)
    }

    val panelTitle = request.title.ifBlank {
        when (request.kind) {
            RequestKind.PERMISSION -> "Permission requested"
            RequestKind.QUESTION -> "The agent has a question"
            RequestKind.EXTERNAL -> "Resolve in OpenCode"
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = cs.surfaceContainerLowest,
        border = BorderStroke(1.5.dp, cs.primary),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(cs.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    VoxIcon(kindGlyph, null, size = 19.dp, tint = cs.onPrimaryContainer)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = kindLabel,
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
                        color = cs.primary,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(kindSubtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(panelTitle, style = MaterialTheme.typography.titleLarge, color = cs.onSurface)
            if (request.detail.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(request.detail, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }
            if (audioPaused) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Resume audio before replying.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(16.dp))

            when (request.kind) {
                RequestKind.PERMISSION -> PermissionActions(
                    locked = controlsLocked,
                    pendingChoice = pendingChoice,
                    onChoose = { decision -> submit(decision, decision) },
                )

                RequestKind.QUESTION -> QuestionActions(
                    request = request,
                    locked = controlsLocked,
                    pendingChoice = pendingChoice,
                    customText = customText,
                    onCustomTextChange = { customText = it },
                    onChooseOption = { value -> submit(value, value) },
                    onSendCustom = {
                        val answer = customText.trim()
                        if (answer.isNotEmpty()) submit(CUSTOM_CHOICE, answer)
                    },
                )

                RequestKind.EXTERNAL -> ExternalInstructions()
            }
        }
    }
}

@Composable
private fun PermissionActions(
    locked: Boolean,
    pendingChoice: String?,
    onChoose: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        VoxPrimaryButton(
            text = if (pendingChoice == "once") "Allowing once…" else "Allow once",
            onClick = { onChoose("once") },
            glyph = if (pendingChoice == "once") null else Glyph.Check,
            loading = pendingChoice == "once",
            enabled = !locked,
            minHeight = 54.dp,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        VoxSecondaryButton(
            text = if (pendingChoice == "reject") "Rejecting…" else "Reject",
            onClick = { onChoose("reject") },
            loading = pendingChoice == "reject",
            enabled = !locked,
            contentColor = cs.error,
            outlineColor = cs.error.copy(alpha = 0.45f),
            minHeight = 52.dp,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Allow once approves only this request. Voxsmith never approves automatically.",
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
    }
}

@Composable
private fun QuestionActions(
    request: Request,
    locked: Boolean,
    pendingChoice: String?,
    customText: String,
    onCustomTextChange: (String) -> Unit,
    onChooseOption: (String) -> Unit,
    onSendCustom: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val options = request.options.entries.toList()
    Column(Modifier.fillMaxWidth()) {
        if (options.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEach { entry ->
                    QuestionOptionButton(
                        label = entry.value.ifBlank { entry.key },
                        loading = pendingChoice == entry.key,
                        enabled = !locked,
                        onClick = { onChooseOption(entry.key) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (request.custom) {
            if (options.isNotEmpty()) Spacer(Modifier.height(12.dp))
            VoxTextField(
                value = customText,
                onValueChange = onCustomTextChange,
                label = "Custom answer",
                placeholder = "Type your answer",
                supporting = "Sent as written to the pending question.",
                enabled = !locked,
                singleLine = false,
                maxLines = 5,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Default,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            VoxPrimaryButton(
                text = if (pendingChoice == CUSTOM_CHOICE) "Sending answer…" else "Send answer",
                onClick = onSendCustom,
                glyph = if (pendingChoice == CUSTOM_CHOICE) null else Glyph.ArrowUp,
                loading = pendingChoice == CUSTOM_CHOICE,
                enabled = !locked && customText.isNotBlank(),
                minHeight = 52.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (options.isEmpty() && !request.custom) {
            Text(
                "This question has no answer options and doesn't accept a custom reply.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuestionOptionButton(
    label: String,
    loading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.semantics(mergeDescendants = true) { role = Role.Button },
        shape = RoundedCornerShape(14.dp),
        color = cs.surfaceContainerLow,
        border = BorderStroke(
            width = if (loading) 1.5.dp else 1.dp,
            color = if (loading) cs.primary else cs.outlineVariant.copy(alpha = 0.8f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .alpha(if (enabled || loading) 1f else 0.55f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = cs.primary,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(10.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (!loading) {
                Spacer(Modifier.width(8.dp))
                VoxIcon(Glyph.Chevron, null, size = 16.dp, tint = cs.onSurfaceVariant)
            }
        }
    }
}

/** External (multi-field or conditional) forms cannot be answered here; send people to OpenCode. */
@Composable
private fun ExternalInstructions() {
    val cs = MaterialTheme.colorScheme
    Text(
        "Resolve this request in OpenCode. It can't be answered here; this card clears once the server resolves it.",
        style = MaterialTheme.typography.bodyMedium,
        color = cs.onSurfaceVariant,
    )
}

@Composable
private fun CallDock(
    active: Boolean,
    ending: Boolean,
    muted: Boolean,
    interruption: InterruptionDiagnostics,
    phase: Phase,
    audioPaused: Boolean,
    pendingStart: Boolean,
    canStopSpeaking: Boolean,
    hasSession: Boolean,
    routes: List<Route>,
    selectedRoute: Int?,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onToggleMute: () -> Unit,
    onStopSpeaking: () -> Unit,
    onRoute: (Int) -> Unit,
    callSound: SoundEffect,
    modifier: Modifier = Modifier,
) {
    if (!hasSession) return
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .padding(horizontal = 16.dp)
            .padding(top = 6.dp, bottom = 10.dp),
    ) {
        if (!active) {
            VoxPrimaryButton(
                text = if (phase == Phase.Error) "Start a new call" else "Start call",
                onClick = onStart,
                glyph = Glyph.Mic,
                minHeight = 60.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
                color = cs.surfaceContainerHigh,
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.65f)),
                shadowElevation = 3.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                ) {
                    val interruptionFeedback = if (ending || audioPaused || pendingStart) {
                        null
                    } else {
                        interruptionFeedbackText(interruption, muted)
                    }
                    if (interruptionFeedback != null) {
                        Text(
                            text = interruptionFeedback,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val muteContainer = if (muted) cs.primary else cs.secondaryContainer
                        val muteContent = if (muted) cs.onPrimary else cs.onSecondaryContainer
                        Button(
                            onClick = { if (!audioPaused && !pendingStart) onToggleMute() },
                            enabled = !ending && !audioPaused && !pendingStart,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 64.dp),
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = muteContainer,
                                contentColor = muteContent,
                                disabledContainerColor = muteContainer.copy(alpha = 0.5f),
                                disabledContentColor = muteContent.copy(alpha = 0.6f),
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            val tint = LocalContentColor.current
                            VoxIcon(
                                glyph = if (muted) Glyph.Mic else Glyph.MicOff,
                                contentDescription = null,
                                size = 22.dp,
                                tint = tint,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = if (muted) "Unmute" else "Mute",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = tint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (muted) "Tap to talk" else "Pause the mic",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tint.copy(alpha = 0.78f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Button(
                            onClick = onEnd,
                            enabled = !ending,
                            modifier = Modifier
                                .heightIn(min = 64.dp)
                                .widthIn(min = 96.dp),
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.error,
                                contentColor = cs.onError,
                                disabledContainerColor = cs.error.copy(alpha = 0.5f),
                                disabledContentColor = cs.onError.copy(alpha = 0.8f),
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            if (ending) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = cs.onError,
                                    strokeWidth = 2.2.dp,
                                )
                            } else {
                                VoxIcon(Glyph.Close, null, size = 18.dp, tint = LocalContentColor.current)
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (pendingStart) "Cancel" else "End",
                                style = MaterialTheme.typography.labelLarge,
                                color = LocalContentColor.current,
                                maxLines = 1,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DockAction(
                            text = "Stop speaking",
                            glyph = Glyph.Stop,
                            onClick = onStopSpeaking,
                            enabled = !ending && !pendingStart && !audioPaused && canStopSpeaking,
                            modifier = Modifier.weight(1f),
                        )
                        Box(Modifier.weight(1f)) {
                            RouteButton(
                                routes = routes,
                                selectedRoute = selectedRoute,
                                enabled = !ending && !audioPaused && !pendingStart,
                                onRoute = onRoute,
                                callSound = callSound,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockAction(
    text: String,
    glyph: Glyph,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (enabled) cs.outlineVariant else cs.outlineVariant.copy(alpha = 0.5f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = cs.surfaceContainerLow,
            contentColor = cs.onSurface,
            disabledContainerColor = cs.surfaceContainerLow.copy(alpha = 0.55f),
            disabledContentColor = cs.onSurface.copy(alpha = 0.38f),
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
    ) {
        VoxIcon(glyph, null, size = 18.dp, tint = LocalContentColor.current)
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Composable
private fun RouteButton(
    routes: List<Route>,
    selectedRoute: Int?,
    enabled: Boolean,
    onRoute: (Int) -> Unit,
    callSound: SoundEffect,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    val current = routes.firstOrNull { it.id == selectedRoute }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    Box(modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics {
                    stateDescription = current?.label?.takeIf { it.isNotBlank() } ?: "Default route"
                },
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, if (enabled) cs.outlineVariant else cs.outlineVariant.copy(alpha = 0.5f)),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = cs.surfaceContainerLow,
                contentColor = cs.onSurface,
                disabledContainerColor = cs.surfaceContainerLow.copy(alpha = 0.55f),
                disabledContentColor = cs.onSurface.copy(alpha = 0.38f),
            ),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
        ) {
            VoxIcon(Glyph.Speaker, null, size = 18.dp, tint = LocalContentColor.current)
            Spacer(Modifier.width(6.dp))
            Text("Audio", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Spacer(Modifier.width(3.dp))
            VoxIcon(Glyph.ChevronDown, null, size = 15.dp, tint = LocalContentColor.current)
        }
        if (expanded && enabled) DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(min = 220.dp, max = 300.dp),
            shape = RoundedCornerShape(18.dp),
            containerColor = cs.surfaceContainerHigh,
        ) {
            CompositionLocalProvider(LocalSoundEffect provides callSound) {
                Text(
                    text = "AUDIO OUTPUT",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp),
                )
                if (routes.isEmpty()) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                "No audio routes available",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                            )
                        },
                        onClick = {},
                        enabled = false,
                    )
                } else {
                    routes.forEach { route ->
                        val isCurrent = route.id == selectedRoute
                        val trailing: (@Composable () -> Unit)? = if (isCurrent) {
                            {
                                Text(
                                    text = "Current",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onPrimaryContainer,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(cs.primaryContainer)
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        } else {
                            null
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = route.label.ifBlank { "Route ${route.id}" },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = cs.onSurface,
                                )
                            },
                            onClick = {
                                expanded = false
                                if (!isCurrent && enabled) onRoute(route.id)
                            },
                            modifier = Modifier.semantics { selected = isCurrent },
                            leadingIcon = {
                                if (isCurrent) {
                                    VoxIcon(Glyph.Check, null, size = 18.dp, tint = cs.primary)
                                } else {
                                    Spacer(Modifier.size(18.dp))
                                }
                            },
                            trailingIcon = trailing,
                        )
                    }
                }
            }
        }
    }
}
