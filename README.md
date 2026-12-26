# Voxsmith v0.4.1

Voxsmith is an independent native Android voice client for OpenCode V2. It connects to one HTTPS OpenCode server, lets you choose a session, and runs a hands-free voice call: Android speech recognition turns your speech into a prompt, and Android TTS reads the answer. By default a call ends when you leave the app; the optional **Background conversations** setting (default off) lets an active call continue after Home or screen lock. **Automatic microphone mute** and **Call sound effects** are on by default and apply to the next call; see below for their limited scope. Voxsmith is a single `:app` Android project and has no affiliation with Anomaly or OpenCode.

## What it does

- Connects to an OpenCode v2.6.7 server over HTTPS using a password or a one-time pairing code.
- Lists sessions with title and directory so you can pick the project; paging loads more sessions.
- Runs multiple automatic voice turns per call after you press **Start call**. Recognizer and TTS waits are bounded, non-recoverable speech-provider failures end the call immediately, and after playback a 250 ms pause precedes listening again. Retry bounds and failure classes are in [architecture.md](docs/architecture.md#call-flow-and-speech-behavior).
- **Automatic microphone mute** (default on, next call): on preserves the three-blank auto-mute and Unmute hint while the call stays active; off keeps the call unmuted and automatically retries silence with capped backoff only while the call is active. Off-mode retries add battery use and microphone exposure with listening gaps; manual Mute still cancels pending retry and stops listening until Unmute. See [architecture.md](docs/architecture.md#automatic-microphone-mute-call-diagnostics-and-call-sound-effects-v041-default-on).
- **Call sound effects** (default on, next call): off suppresses Voxsmith's controllable Compose call-screen clicks only. Voxsmith emits no earcons, notification audio stays silent, and Android/speech-provider recognition tones may remain and are not controlled by this setting; details and limits are in [architecture.md](docs/architecture.md#automatic-microphone-mute-call-diagnostics-and-call-sound-effects-v041-default-on).
- **Background conversations** (optional, default off, applied to the next call, independent of Natural interruption): keeps an active call running after Home or screen lock. Start it from the visible call screen; the ongoing notification shows status and provides **Mute**, **Unmute** (after unlocking), and **End** controls, and tapping it returns to the call.
- Reads the final reply from OpenCode's saved message history and cleans obvious Markdown, code, URLs, and markers before speaking. Cleaning is heuristic: model prose can still contain sensitive content that is read aloud. Stored credentials are never passed to speech.
- **Streaming responses** (on by default, applied to the next call): on eligible simple tool-free replies from a verified v2.6.7 server, Voxsmith may start speaking from confirmed partial text before the reply finishes. Tool-using sessions still wait for the final reply. The final reply is authoritative: later conflicting text can silence remaining speech, but audio already played cannot be taken back. Details and eligibility limits are in [protocol.md](docs/protocol.md) and [architecture.md](docs/architecture.md).
- **Natural interruption** (optional, off by default, applied to the next call): lets you speak during playback to stop the reply and queue a follow-up. See below and [architecture.md](docs/architecture.md).
- Tap the playback indicator during a call to inspect the current or last reply, including whether playback started early (**Streaming**) or at/after completion (**Settled**), and, when enabled, interruption details in memory. The call diagnostic dialog shows fixed microphone transition/reason categories and automatic-mute/sound-effects preference states, the latest reason, cumulative restart count, and last-failure recoverability in memory only.

## Natural interruption (optional, default off)

Turn on **Natural interruption** in **Settings** before starting a call; it applies to the next call.

- **Routes:** works only on an active, unmuted call using a built-in earpiece or speaker. Choose **Phone** (earpiece) or **Speaker** in the active call. Wired, Bluetooth, car, USB, and unsupported routes or speech providers stay on the manual **Stop speaking** flow; do not assume every provider or route works.
- **Microphone during playback:** while monitoring, Voxsmith temporarily listens during playback, so Android's microphone privacy indicator may appear. Capture stays in RAM only, is never written to disk or logs, is zeroed after use, and the microphone capture is released before on-device recognition runs on the buffered audio.
- **Reversible pause:** when speech looks likely, playback pauses on the same player. If the candidate is blank, rejected locally, or matches the reply (echo/transcript veto), the same player resumes from where it paused; retries are bounded. Only a confirmed recognition stops the whole local reply once.
- **What it needs:** effective echo cancellation on the device/route and an installed on-device recognizer that accepts buffered input. Weak echo removal can cause echo or false candidates (which should reject and resume). If the recognizer does not confirm it consumed enough buffered audio, Voxsmith disables Natural interruption for the rest of that call and the playback indicator shows why; manual **Stop speaking** still works, and a new call can try again. Short words are still frequently missed, even with a narrow fallback for very brief commands, and words spoken at the exact start of playback may be missed.
- **Queued follow-up:** at most one recognized follow-up is held in memory and sent once only after the current reply reaches settled idle and readiness checks pass; it is never retried. **End**, other hard call end, hard audio loss, or a call error drops pending text; when Background conversations is off, genuine backgrounding/exit also ends the call and drops it. After a confirmed interruption, **Stop speaking** is unavailable and cannot revoke the accepted follow-up; use **End** to clear it—leaving the app does not drop queued work while Background conversations is enabled.
- **Explicit controls:** permission and question/form requests persist until you answer them explicitly or resolve them in OpenCode. Voxsmith never interrupts the remote session or cancels server-side work.

## Controls

- **Mute** (in the app or notification) closes the microphone and interruption monitor until **Unmute**; it does not stop current audio. Notification **Unmute** requires the device to be unlocked and an explicit action. Manual Mute cancels any pending automatic retry and is not overridden by **Automatic microphone mute**; **Unmute** resumes listening.
- **Stop speaking** stops local playback and suppresses further speech for that turn. The call and audio ownership stay active; if remote work is still running, Voxsmith waits for idle, audio drain, and the 250 ms settle before listening again. It works even when Natural interruption is off or unavailable, and it cannot cancel remote work or revoke an accepted follow-up.
- **Phone / Speaker / audio route** can be selected during an active call.
- **End** ends the call: capture, playback, monitoring, queued text, turn observation, and call audio stop, and late updates are discarded. Rotation and other configuration changes keep the call. When **Background conversations** is on, Home or screen lock keeps it running; see [Limitations](#limitations) for other stop conditions. When it is off (default), Home, lock, or other genuine backgrounding/exit ends the call the same way. OpenCode may keep working.
- **Resume audio** after a transient audio-focus or phone-mode interruption: Voxsmith pauses capture and any monitor, stops local speech, releases call audio, and resumes only when you tap **Resume audio** in the app (the notification then offers **Open app** and **End** instead of Mute/Unmute).

## Requirements

- Android 13 or newer (API 33+; target API 37).
- On-device local speech recognition installed for `en-US`, `en-GB`, or `el-GR`, plus an offline TTS voice for that language in Android settings.
- A reachable HTTPS OpenCode v2.6.7 origin. Plain HTTP and server discovery are unsupported.
- A normal Android device needs a system-trusted certificate with a matching hostname. A TLS-terminating proxy must forward SSE (`/api/event`) streaming and `Authorization`, and redact `/auth/connect/<code>` from access logs.
- On Android 17, LAN origins require the local-network permission; use the optional **Allow LAN** button when needed.
- **Background conversations** (optional, default off) asks for microphone and notification permission at **Start call**. Usable notification controls are a Voxsmith requirement, not a universal Android requirement; if notifications or controls are unavailable, the app offers an explicit one-call **Foreground only** fallback. Calls can be started only from the visible app.
- Natural interruption requires a built-in earpiece/speaker route and microphone on a supported device/provider. It requests Android echo/noise cancellation on the call audio path but does not assume it activates or works; other recordings may be silenced or interfere under [Android input-sharing rules](https://developer.android.com/media/platform/sharing-audio-input). Platform speech services, recognizer support, and routes vary by device/OEM; installed language does not prove buffered-input support or first-word capture. See [architecture.md](docs/architecture.md) for details.

## Connect and run

1. Use a dedicated OpenCode v2.6.7 test instance/profile with separate test credentials and an HTTPS origin.
2. Pair from the OpenCode host:
   ```sh
   opencode pair --url https://your-origin
   ```
   Enter the HTTPS origin (`https://your-origin`) and the raw `<code>` suffix from the printed link. Codes expire after 5 minutes and work once. Alternatively enter the origin, username `opencode`, and the server password. Press **Test & save**.
3. In **Settings**, choose language, speech rate, **Streaming responses**, optional **Background conversations**, optional **Natural interruption**, **Automatic microphone mute**, and **Call sound effects** before starting a call; settings apply to the next call. Select a session row (title and directory shown) to open the call screen; recording starts only after you press **Start call** in the visible app.
4. In the call, select **Phone**, **Speaker**, or another available route, then speak. The app posts your prompt, shows Waiting/Reconnecting states, reads the settled reply, and speaks it; eligible streaming turns may start early. Tap the playback indicator for current/latest turn details and call diagnostics. Recognizer and TTS waits are bounded.

## Privacy

- No telemetry, analytics, ads, accounts, or extra backend. Voxsmith talks only to the OpenCode origin you configure and the platform speech services on the device; OpenCode and its model providers handle prompt and reply data under their own policies.
- No silent cloud speech fallback, no bundled speech models, and no separate model/VAD for Natural interruption. It uses installed Android recognizer and TTS services.
- Stored settings (origin, account, selected session ID, credential, and call preferences) are encrypted with Android Keystore AES-GCM in app-private storage. Voxsmith stores no raw audio, keeps the active transcript only in memory (latest 100 lines) for the current call, and logs no secrets, pairing codes, credentials, or message contents. OpenCode retains server-side session history.
- Background-call notifications show only generic statuses and controls, never prompts, replies, transcripts, route IDs, or credentials; actions use private immutable per-call intents through an unexported receiver. Call state stays in memory only.
- Natural interruption buffers stay in RAM only (a reference resampled from TTS output to 16 kHz mono, up to 800 ms pre-roll within a 30 s total cap) and are zeroed after use or cancellation. Recognized follow-up text exists only in one in-memory queue. Interruption counts and last timings stay in memory for the call; streaming details reset on the next non-blank prompt or call end.
- Use separate test credentials and keep personal OpenCode servers isolated.

## Build and install

Prerequisites: JDK 21 (`JAVA_HOME`), Android SDK Platform 37.0 stable with Build-Tools, and `ANDROID_HOME`/`ANDROID_SDK_ROOT` or `local.properties` pointing to the SDK. Use the Gradle wrapper:

```sh
./gradlew clean
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```

Install the debug APK in place on the intended device (use `-s <serial>` if more than one device is connected):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Confirm the target device/serial before installing. `-r` preserves the app identity and encrypted settings; do not uninstall Voxsmith or clear its app data/settings when updating. APK path: `app/build/outputs/apk/debug/app-debug.apk`.

### Tests and checks

```sh
VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --rerun-tasks
```

- Automated/install and physical verification status for v0.4.1 is in [docs/testing.md](docs/testing.md#v041-verification-status) (physical A–F not run). Historical v0.4.0 results (A and B user-confirmed, C–I skipped), v0.3.0 results (C4 and E–J skipped), and v0.2.0 figures remain historical only.
- Use the safe serial-scoped disposable-emulator steps in [docs/testing.md](docs/testing.md). Enter synthetic data only; `adb` logs shell input, so never enter secrets through adb or while capturing logcat.
- `VOXSMITH_INTEGRATION=1` enables the three opt-in isolated loopback OpenCode 2.6.7 tests (two-turn baseline, streaming/tool control, queued barge-in) with a fake provider and fake speech/audio; it needs `opencode` 2.6.7 on `PATH`.
- Natural interruption needs physical listening checks for echo, false triggers, short/first-word speech, and routes; emulator, synthetic, and host checks cannot prove recognition, audibility, or device behavior.

## Limitations

- OpenCode support targets the experimental v2.6.7 API; other server versions may differ. HTTPS is required; Android 17 LAN access needs the runtime permission.
- Speech requires installed on-device languages and offline TTS voices; availability, latency, and Greek quality vary by device/OEM.
- Prompts are text-only. Inbox, wait, and full-state re-fetch are not included. Turn settlement uses bounded history lookup; a prompt outside fetched pages fails confirmation, and another user message mid-turn fails explicitly.
- **Streaming responses** is limited to confirmed snapshots on verified v2.6.7 with a single unambiguous tool-free step; other servers and normal tool-capable sessions wait for completion. Conflicting later text may silence remaining audio, but already-played audio cannot be retracted.
- Permissions offer only `once`/`reject`; forms support one simple visible string field. Unsupported requests block until resolved in OpenCode.
- **Natural interruption** is off by default, next-call only, and works only on active built-in earpiece/speaker calls with a supporting provider; other routes/providers stay manual. Echo cancellation, buffered-input support, and first-word capture are not guaranteed, and short words are still frequently missed; blank/rejected/echo candidates resume the same player with bounded retries, and failure to confirm enough buffered audio disables interruption for the rest of that call until a new call. The queued follow-up posts once after idle and readiness checks, is never retried, and readiness checks are non-atomic, so other clients can still race/steer. **End**, hard call end, or hard audio loss drops pending text; **Stop speaking** cannot revoke an accepted follow-up. No separate VAD/model, cloud fallback, POST retries, or remote interrupt request; latency targets are goals, not measured claims. Protocol and trade-off details are in [protocol.md](docs/protocol.md) and [architecture.md](docs/architecture.md).
- The **Background conversations** setting is off by default, encrypted with settings, applies to the next call, and is independent of Natural interruption. Home/lock continues while enabled, but **End**, notification dismissal on Android 14+, Recents removal, hard focus/route or microphone loss, force/Task Manager stop, or process death ends the call; nothing resumes automatically. The nonexported service uses only `microphone|mediaPlayback` foreground types; no phone/Telecom permissions, phone-call service type, app-owned wake lock, or restore is added. Hard focus/route loss or mic block can end the call even after a transient interruption; phone-call detection is not guaranteed; keyguard/Doze, actual speech/TTS providers, and OEM power management ([Samsung example](https://developer.samsung.com/mobile/app-management.html)) can restrict speech or background execution, and screen-off speech is not guaranteed.
- Reconnect never resubmits prompts; no local turn intent is persisted. **End** leaves remote work running and discards late updates.

## License and notices

Voxsmith is released under the [MIT License](LICENSE). Bundled dependency notices are included in the app at [third-party notices](app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt) and [Apache License 2.0](app/src/main/assets/licenses/APACHE-2.0.txt). Natural interruption, Background conversations, and v0.4.1 automatic microphone mute/sound effects add no bundled speech model, native library, or audio engine dependency.

## Documentation

- [Architecture](docs/architecture.md)
- [Protocol contract](docs/protocol.md)
- [Testing and manual field checks](docs/testing.md)
- [Roadmap](docs/roadmap.md)
- [Agent guide](AGENTS.md)
