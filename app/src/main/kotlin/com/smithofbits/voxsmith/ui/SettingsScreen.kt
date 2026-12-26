package com.smithofbits.voxsmith.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.smithofbits.voxsmith.app.DEFAULT_AUTOMATIC_MICROPHONE_MUTE
import com.smithofbits.voxsmith.app.DEFAULT_BACKGROUND_CONVERSATIONS
import com.smithofbits.voxsmith.app.DEFAULT_CALL_SOUND_EFFECTS
import com.smithofbits.voxsmith.app.DEFAULT_NATURAL_INTERRUPTION
import java.net.URI
import java.util.Locale
import kotlin.math.round
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val APP_VERSION = "0.4.1"
private const val BACKGROUND_CONVERSATIONS_DESCRIPTION =
    "Keep the call running in the background or with the screen locked. The microphone may remain active until you mute or end the call. Ongoing notification controls show call status and provide Mute, Unmute, and End. Applies to the next call."
private const val AUTOMATIC_MICROPHONE_MUTE_DESCRIPTION =
    "Automatically mute the microphone after extended inactivity."
private const val CALL_SOUND_EFFECTS_DESCRIPTION =
    "Play audible feedback when the call changes state."
private const val CALL_BEHAVIOR_CAVEAT =
    "Both settings apply to the next call. With auto-mute off, listening restarts after silence until you mute or end the call. Turning sounds off silences call controls, but Android or the recognizer may still play tones."
private const val MIN_RATE = 0.5f
private const val MAX_RATE = 2.0f
private const val RATE_STEPS = 14
private val LANGUAGE_CODES = listOf("en-US", "en-GB", "el-GR")

private fun languageName(code: String): String = when (code) {
    "en-US" -> "English (US)"
    "en-GB" -> "English (UK)"
    "el-GR" -> "Greek"
    else -> code
}

private fun clampRate(value: Float): Float =
    if (value.isFinite()) value.coerceIn(MIN_RATE, MAX_RATE) else 1f

private fun roundRate(value: Float): Float {
    val clamped = clampRate(value)
    return (round(clamped * 10f) / 10f).coerceIn(MIN_RATE, MAX_RATE)
}

private fun rateLabel(rate: Float): String = String.format(Locale.US, "%.1f×", rate)

/** Mirrors the server-origin rules so mistakes are explained before a network round trip. */
private fun originProblem(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    if (text.length > 2048) return "Server address is too long."
    if (text.any { it.isWhitespace() || it.isISOControl() }) return "Enter a valid server address."
    val uri = try {
        URI(text)
    } catch (_: Exception) {
        return "Enter a valid server address."
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) return "Server address must use HTTPS."
    if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return "Enter a valid server address."
    if (uri.host.isNullOrBlank()) return "Enter a valid server address."
    if (uri.rawQuery != null || uri.rawFragment != null) return "Remove the query or fragment from the server address."
    val path = uri.rawPath
    if (!path.isNullOrEmpty() && path != "/") return "Use only the origin, without a path."
    if (uri.port != -1 && uri.port !in 1..65535) return "Enter a valid port."
    return null
}

/**
 * The unconfigured first-run screen and ongoing settings screen. Non-secret fields may
 * survive configuration changes, but the secret and transient attempt state are plain
 * remembered state only; the secret clears after a successful test, a mode switch, or forget.
 */
@Composable
fun SettingsScreen(
    saved: Boolean,
    origin: String,
    username: String,
    language: String,
    rate: Float,
    streaming: Boolean,
    serverVersion: String?,
    busy: Boolean,
    error: String?,
    callActive: Boolean,
    onConnect: (origin: String, username: String, secret: String, pair: Boolean) -> Unit,
    onSpeech: (language: String, rate: Float) -> Unit,
    onStreaming: (Boolean) -> Unit,
    onForget: () -> Unit,
    onBack: () -> Unit,
    onBrowseSessions: () -> Unit,
    naturalInterruption: Boolean = DEFAULT_NATURAL_INTERRUPTION,
    onNaturalInterruption: (Boolean) -> Unit = {},
    backgroundConversations: Boolean = DEFAULT_BACKGROUND_CONVERSATIONS,
    onBackgroundConversations: (Boolean) -> Unit = {},
    automaticMicrophoneMute: Boolean = DEFAULT_AUTOMATIC_MICROPHONE_MUTE,
    onAutomaticMicrophoneMute: (Boolean) -> Unit = {},
    callSoundEffects: Boolean = DEFAULT_CALL_SOUND_EFFECTS,
    onCallSoundEffects: (Boolean) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val vx = VoxTheme.colors
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val initialLanguage = if (language in LANGUAGE_CODES) language else "en-US"
    val initialUsername = username.ifBlank { "opencode" }

    // System Back returns to Sessions once a connection is saved; first-run Back leaves the app.
    BackHandler(enabled = saved) { onBack() }

    var originInput by rememberSaveable { mutableStateOf(origin) }
    var usernameInput by rememberSaveable { mutableStateOf(initialUsername) }
    var passwordUsername by rememberSaveable { mutableStateOf(initialUsername) }
    var pairMode by rememberSaveable { mutableStateOf(false) }
    var languageInput by rememberSaveable { mutableStateOf(initialLanguage) }
    // Kept as a VM-backed draft; speech() commits each change so nothing is lost on recreation.
    var rateInput by remember { mutableFloatStateOf(clampRate(rate)) }
    var secret by remember { mutableStateOf("") }
    var revealSecret by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var sawBusy by remember { mutableStateOf(false) }
    var savedAtStart by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }

    val lanSupported = Build.VERSION.SDK_INT >= 37
    var lanGranted by remember {
        mutableStateOf(
            lanSupported &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED,
        )
    }
    // Shown only after an explicit denial; never auto-retries the system permission prompt.
    var lanDenied by remember { mutableStateOf(false) }
    val lanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        lanGranted = granted
        lanDenied = !granted
    }
    DisposableEffect(lifecycleOwner, lanSupported) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && lanSupported) {
                val granted = context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                    PackageManager.PERMISSION_GRANTED
                lanGranted = granted
                if (granted) lanDenied = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // If saved settings arrive after the first frame, fill an untouched form with them.
    LaunchedEffect(saved) {
        if (saved && originInput.isBlank() && origin.isNotBlank()) {
            originInput = origin
            if (usernameInput.isBlank()) {
                usernameInput = username.ifBlank { "opencode" }
                passwordUsername = usernameInput
            }
        }
    }

    val working = pending || busy
    val originTrim = originInput.trim()
    val originIssue = originProblem(originInput)
    val originError = originInput.isNotBlank() && originIssue != null
    val originValid = originInput.isNotBlank() && originIssue == null
    val effectiveUsername = if (pairMode) "opencode" else usernameInput.trim()
    val usernameColon = !pairMode && effectiveUsername.contains(':')
    val usernameInvalid = effectiveUsername.isEmpty() ||
        effectiveUsername.length > 128 ||
        effectiveUsername.any { it.isISOControl() } ||
        usernameColon
    val storedOrigin = origin.trim()
    // One-time codes always need fresh input; a saved password is reusable only for the same target.
    val reuseAvailable = saved && !pairMode && originTrim == storedOrigin && effectiveUsername == username
    val dirty = saved && (originTrim != storedOrigin || effectiveUsername != username || secret.isNotBlank())
    val canSubmit = originValid && !usernameInvalid && (secret.isNotBlank() || reuseAvailable) && !working && !callActive

    val secretLabel = if (pairMode) "One-time code" else "Password"
    val secretPlaceholder = when {
        reuseAvailable -> "Saved — leave blank to reuse"
        pairMode -> "Pairing code"
        else -> "Server password"
    }
    val secretHelp = when {
        secret.isNotBlank() && pairMode -> "Raw single-use code, redeemed once over HTTPS. Never stored."
        secret.isNotBlank() -> "Encrypted on this device after the test succeeds."
        reuseAvailable -> "Saved password will be reused."
        pairMode -> "Raw single-use code from OpenCode pairing."
        saved -> "Enter the password for this server and username."
        else -> "Password for this server account."
    }

    val latestBusy by rememberUpdatedState(busy)
    val latestError by rememberUpdatedState(error)
    val latestSaved by rememberUpdatedState(saved)

    fun submitConnect() {
        if (!canSubmit) return
        focusManager.clearFocus()
        attempted = true
        pending = true
        sawBusy = false
        savedAtStart = saved
        onConnect(originTrim, effectiveUsername, secret, pairMode)
    }

    fun performForget() {
        focusManager.clearFocus()
        onForget()
        originInput = ""
        usernameInput = "opencode"
        passwordUsername = "opencode"
        pairMode = false
        secret = ""
        revealSecret = false
        languageInput = "en-US"
        rateInput = 1f
        attempted = false
        pending = false
        sawBusy = false
        scope.launch { scrollState.animateScrollTo(0) }
    }

    // connect() either fails synchronously (error, no busy) or flips busy true->false.
    LaunchedEffect(pending, busy, error, saved) {
        if (!pending) {
            sawBusy = false
            return@LaunchedEffect
        }
        if (busy) {
            sawBusy = true
            return@LaunchedEffect
        }
        if (sawBusy) {
            pending = false
            sawBusy = false
            if (error == null || (saved && !savedAtStart)) {
                secret = ""
                onBrowseSessions()
            } else {
                scrollState.animateScrollTo(0)
            }
            return@LaunchedEffect
        }
        delay(320)
        if (!pending) return@LaunchedEffect
        if (latestBusy) {
            sawBusy = true
            return@LaunchedEffect
        }
        pending = false
        if (latestError == null && latestSaved) {
            secret = ""
            onBrowseSessions()
        } else if (latestError != null) {
            scrollState.animateScrollTo(0)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(cs.background),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 640.dp)
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(scrollState)
                .padding(horizontal = 24.dp),
        ) {
            Spacer(Modifier.height(8.dp))

            // Brand row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (saved) {
                    VoxIconButton(Glyph.Back, "Back to sessions", onClick = onBack, tint = cs.onSurface)
                    Spacer(Modifier.width(2.dp))
                }
                VoxMark(size = 36.dp)
                Spacer(Modifier.width(10.dp))
                Text("Voxsmith", style = MaterialTheme.typography.headlineSmall, color = cs.onSurface)
                Spacer(Modifier.weight(1f))
                Surface(shape = RoundedCornerShape(50), color = cs.surfaceContainerHigh) {
                    Text(
                        text = "v$APP_VERSION",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            SectionLabel(if (saved) "Connection & voice" else "First-run setup")
            Spacer(Modifier.height(8.dp))
            Text(
                text = if (saved) "Server & voice." else "Connect your OpenCode server.",
                style = MaterialTheme.typography.headlineLarge,
                color = cs.onBackground,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = if (saved) "Update your connection or tune spoken replies." else "Pair over HTTPS and save on this device.",
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            // Connection state is shown only when there is something to say: error, progress, or saved.
            if (error != null) {
                VoxBanner(
                    tone = BannerTone.Error,
                    title = if (attempted) "Connection test failed" else "Something went wrong",
                    message = error,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(16.dp))
            } else if (working) {
                VoxBanner(
                    tone = BannerTone.Info,
                    title = "Testing connection…",
                    message = "Verifying the HTTPS origin and credentials.",
                    loading = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(16.dp))
            } else if (saved) {
                VoxBanner(
                    tone = BannerTone.Success,
                    title = "Saved on this device",
                    message = when {
                        dirty -> "Unsaved edits above. Run Test & save to apply them."
                        !serverVersion.isNullOrBlank() ->
                            "OpenCode ${serverVersion.trim()} verified. Credentials are stored on this device."
                        else ->
                            "Credentials are stored on this device."
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(16.dp))
            }

            SectionLabel("Connection")
            Spacer(Modifier.height(10.dp))
            VoxTextField(
                value = originInput,
                onValueChange = { originInput = it },
                label = "Server origin",
                placeholder = "https://vox.example.com",
                supporting = if (originError) originIssue else null,
                isError = originError,
                enabled = !working,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            VoxTextField(
                value = usernameInput,
                onValueChange = { if (!pairMode) usernameInput = it },
                label = "Username",
                supporting = when {
                    usernameColon -> "Username can't contain ':'."
                    usernameInvalid -> "Enter a valid username (up to 128 characters)."
                    else -> null
                },
                isError = usernameInvalid,
                enabled = !working && !pairMode,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(12.dp))
            ChoiceTabs(
                options = listOf("Password", "One-time code"),
                selectedIndex = if (pairMode) 1 else 0,
                onSelect = { index ->
                    val nextPair = index == 1
                    if (nextPair != pairMode) {
                        if (nextPair) {
                            passwordUsername = usernameInput
                            usernameInput = "opencode"
                        } else {
                            usernameInput = passwordUsername.ifBlank { "opencode" }
                        }
                        pairMode = nextPair
                        secret = ""
                        revealSecret = false
                    }
                },
                enabled = !working,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            VoxTextField(
                value = secret,
                onValueChange = { secret = it },
                label = secretLabel,
                placeholder = secretPlaceholder,
                supporting = secretHelp,
                enabled = !working,
                visualTransformation = if (revealSecret) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitConnect() }),
                trailingIcon = {
                    VoxIconButton(
                        glyph = if (revealSecret) Glyph.EyeOff else Glyph.Eye,
                        contentDescription = if (revealSecret) "Hide $secretLabel" else "Show $secretLabel",
                        onClick = { revealSecret = !revealSecret },
                        enabled = !working,
                        tint = cs.onSurfaceVariant,
                        iconSize = 20.dp,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )

            // Android 17 (API 37) LAN permission is optional and requested only from this button.
            if (lanSupported) {
                Spacer(Modifier.height(8.dp))
                if (!lanGranted) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = cs.surfaceContainerLow,
                        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.8f)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "Local network (optional)",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = cs.onSurface,
                                    )
                                    Text(
                                        "Only for an Android 17+ LAN server.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                VoxSecondaryButton(
                                    text = "Allow LAN",
                                    onClick = { lanLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) },
                                    enabled = !working,
                                    minHeight = 48.dp,
                                    containerColor = cs.surfaceContainer,
                                )
                            }
                            if (lanDenied) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "LAN access denied. Allow Nearby devices in Android settings for a local server.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.error,
                                    modifier = Modifier.padding(end = 4.dp),
                                )
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        VoxIcon(Glyph.Check, null, size = 16.dp, tint = vx.success)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Local network access allowed",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            if (callActive) {
                VoxBanner(
                    tone = BannerTone.Warning,
                    title = "Call in progress",
                    message = "End the active call before testing or changing the saved connection.",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }
            VoxPrimaryButton(
                text = if (working) "Testing connection…" else "Test & save",
                onClick = { submitConnect() },
                glyph = if (working) null else Glyph.Check,
                loading = working,
                enabled = canSubmit,
                minHeight = 58.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!canSubmit && !working && !callActive && (originInput.isNotEmpty() || secret.isNotEmpty() || attempted)) {
                val hint = when {
                    !originValid -> "Enter a valid HTTPS origin to continue."
                    usernameInvalid -> if (usernameColon) "Remove ':' from the username to continue." else "Enter a valid username to continue."
                    pairMode -> "Enter the one-time code to continue."
                    saved && !reuseAvailable -> "Enter the password; the saved one is tied to a different server or username."
                    else -> "Enter the password to continue."
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            if (saved) {
                Spacer(Modifier.height(10.dp))
                VoxSecondaryButton(
                    text = "Browse sessions",
                    onClick = onBrowseSessions,
                    glyph = Glyph.Chevron,
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                VoxSecondaryButton(
                    text = "Forget connection",
                    onClick = { confirmForget = true },
                    enabled = !working && !callActive,
                    contentColor = cs.error,
                    outlineColor = cs.error.copy(alpha = 0.45f),
                    minHeight = 50.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(30.dp))
            VoxDivider()
            Spacer(Modifier.height(22.dp))
            SectionLabel("Voice")
            Spacer(Modifier.height(8.dp))
            Text("Spoken replies", style = MaterialTheme.typography.titleLarge, color = cs.onBackground)
            Spacer(Modifier.height(4.dp))
            Text(
                "Language and rate for replies read aloud. Changes save automatically.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )

            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Language",
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    languageName(languageInput),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            ChoiceTabs(
                options = LANGUAGE_CODES,
                selectedIndex = LANGUAGE_CODES.indexOf(languageInput).coerceAtLeast(0),
                onSelect = { index ->
                    val next = LANGUAGE_CODES[index]
                    if (next != languageInput) {
                        languageInput = next
                        onSpeech(next, rateInput)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Speaking rate",
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(rateLabel(rateInput), style = MaterialTheme.typography.titleMedium, color = cs.primary)
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                VoxIconButton(
                    glyph = Glyph.Minus,
                    contentDescription = "Decrease speaking rate",
                    onClick = {
                        val next = roundRate(rateInput - 0.1f)
                        if (next != rateInput) {
                            rateInput = next
                            onSpeech(languageInput, next)
                        }
                    },
                    enabled = rateInput > MIN_RATE + 0.001f,
                    container = cs.surfaceContainerHigh,
                    iconSize = 18.dp,
                )
                Slider(
                    value = rateInput,
                    onValueChange = { rateInput = roundRate(it) },
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp)
                        .semantics { contentDescription = "Speaking rate" },
                    valueRange = MIN_RATE..MAX_RATE,
                    steps = RATE_STEPS,
                    onValueChangeFinished = { onSpeech(languageInput, rateInput) },
                    colors = SliderDefaults.colors(
                        thumbColor = cs.primary,
                        activeTrackColor = cs.primary,
                        inactiveTrackColor = cs.surfaceContainerHighest,
                        activeTickColor = Color.Transparent,
                        inactiveTickColor = Color.Transparent,
                    ),
                )
                VoxIconButton(
                    glyph = Glyph.Plus,
                    contentDescription = "Increase speaking rate",
                    onClick = {
                        val next = roundRate(rateInput + 0.1f)
                        if (next != rateInput) {
                            rateInput = next
                            onSpeech(languageInput, next)
                        }
                    },
                    enabled = rateInput < MAX_RATE - 0.001f,
                    container = cs.surfaceContainerHigh,
                    iconSize = 18.dp,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("0.5× slow", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Text("1.0× normal", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Text("2.0× fast", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }

            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Streaming responses",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Starts speech early for tool-free replies when supported. Tool-enabled sessions wait for completion.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = streaming,
                    onCheckedChange = onStreaming,
                    modifier = Modifier.semantics { contentDescription = "Streaming responses" },
                )
            }

            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Natural interruption",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Interrupt the assistant by speaking while it replies. The microphone remains active during playback.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = naturalInterruption,
                    onCheckedChange = onNaturalInterruption,
                    modifier = Modifier.semantics { contentDescription = "Natural interruption" },
                )
            }

            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Background conversations",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        BACKGROUND_CONVERSATIONS_DESCRIPTION,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = backgroundConversations,
                    onCheckedChange = onBackgroundConversations,
                    enabled = !callActive,
                    modifier = Modifier.semantics { contentDescription = "Background conversations" },
                )
            }

            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Automatic microphone mute",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        AUTOMATIC_MICROPHONE_MUTE_DESCRIPTION,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = automaticMicrophoneMute,
                    onCheckedChange = onAutomaticMicrophoneMute,
                    enabled = !callActive,
                    modifier = Modifier.semantics { contentDescription = "Automatic microphone mute" },
                )
            }

            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Call sound effects",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        CALL_SOUND_EFFECTS_DESCRIPTION,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = callSoundEffects,
                    onCheckedChange = onCallSoundEffects,
                    enabled = !callActive,
                    modifier = Modifier.semantics { contentDescription = "Call sound effects" },
                )
            }

            Spacer(Modifier.height(12.dp))
            Text(
                CALL_BEHAVIOR_CAVEAT,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            Spacer(Modifier.height(20.dp))
            VoxBanner(
                tone = BannerTone.Warning,
                title = "Offline voice packs required",
                message = "Install Android's speech recognition and text-to-speech voice packs for ${languageName(languageInput)} (${languageInput}) before going offline. Voxsmith ships no voice data and downloads nothing; missing packs fail at call setup.",
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(22.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = cs.surfaceContainerLow,
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.7f)),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        VoxIcon(Glyph.Lock, null, size = 16.dp, tint = cs.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        Text("Private by design", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (backgroundConversations) {
                            "Credentials are encrypted on this device. Transcripts stay in memory and clear when a call ends. Background conversations may keep the microphone active until you mute or end the call, with ongoing notification controls."
                        } else {
                            "Credentials are encrypted on this device. Transcripts stay in memory and clear when a call ends. Calls stop when Voxsmith leaves the foreground or the screen locks."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = "Voxsmith $APP_VERSION · " +
                    if (backgroundConversations) "background-capable voice client" else "foreground-only voice client",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(32.dp))
        }
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { if (!working) confirmForget = false },
            containerColor = cs.surfaceContainerHigh,
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    "Forget connection?",
                    style = MaterialTheme.typography.headlineSmall,
                    color = cs.onSurface,
                )
            },
            text = {
                Text(
                    "This removes the saved server, username, encrypted password and selected session from this device. Voice settings return to defaults.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmForget = false
                        performForget()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = cs.error),
                ) {
                    Text("Forget", style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmForget = false }) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                }
            },
        )
    }
}
