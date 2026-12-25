# Voxsmith v0.2.0

Voxsmith is an independent native Android voice client for OpenCode V2. It connects to one HTTPS OpenCode server, lets you choose a session, and runs a hands-free voice call: Android speech recognition turns your speech into a prompt, and Android TTS speaks the answer after OpenCode settles the turn, or can start early from confirmed snapshots on eligible tool-free turns when **Streaming responses** is enabled. Voxsmith is a single `:app` Android project and has no affiliation with Anomaly or OpenCode.

## What it does

- Connects to an OpenCode v2.6.7 server over HTTPS using a password or a one-time pairing code.
- Lists available sessions with title and `location.directory` so you can pick the project; paging loads more sessions.
- Prepares call audio, listens with on-device speech recognition, sends non-blank prompts with a client `msg_...` ID, and can run multiple automatic turns per call. Empty captures retry with 500 ms then 1 s pacing; three consecutive empty captures auto-mute with a hint to Unmute while the call and audio stay active. An actionable speech-provider `VoiceFailure` ends the call immediately. After playback, a 250 ms settling delay precedes listening again.
- Waits for the durable `idle` message and reads final assistant text from message history, validating the prompt acknowledgement (`id`, `sessionID`, `type`). `speech.prepareSpeech` applies heuristic cleaning of Markdown, code, URLs, and obvious marker patterns before TTS reads it; model prose can still contain sensitive content that gets spoken. Voxsmith never sends stored credentials to speech.
- **Streaming responses** in Settings defaults on for new settings and for upgrades missing the key, honors an explicit off choice, and applies to the next call; ordinary tool-capable turns still settle from durable history. When on, Voxsmith may start speaking early only for a single unambiguous tool-free step on a verified OpenCode v2.6.7 server after message snapshots and a read-only live tool check confirm there are no tools. It never reads raw SSE text deltas or changes server configuration; normal tool-capable sessions still wait for completion, even when a turn ultimately uses no tool. The transcript is final: if later text conflicts with speech already started, Voxsmith may suppress the remaining audio rather than guess or replay, and audio already played cannot be retracted. See [protocol.md](docs/protocol.md) and [architecture.md](docs/architecture.md) for eligibility and behavior.
- Tap the indicator during a call to inspect the current or last reply. **Streaming** means playback started before Voxsmith observed completion; **Settled** means it started at or after completion. Times start at prompt submission, and tool availability is shown separately from observed tool use.
- Supports Mute, **Stop speaking**, audio route selection, and **End**. Mute only closes the microphone and keeps it muted until Unmute; it does not stop audio. **Stop speaking** stops local playback and suppresses further speech for that turn; if OpenCode is still busy, Voxsmith will not listen again until the remote turn is idle and the 250 ms settle passes. Neither action cancels remote work. Permission and question/form prompts persist until you explicitly answer them or resolve them in OpenCode.
- Stores no raw audio. The active transcript keeps the latest 100 lines in memory only for the current call, while settings, selected-session metadata, and the credential are sealed with Android Keystore AES-GCM in app-private storage. OpenCode keeps server-side session history.

## Requirements

- Android 13 or newer (API 33+; target API 37).
- On-device local speech recognition installed for the chosen language: `en-US`, `en-GB`, or `el-GR`. Also install an offline TTS voice for that language in Android settings.
- An HTTPS OpenCode v2.6.7 origin reachable by the phone. Plain HTTP and server discovery are unsupported.
- On a normal Android device, the origin needs a system-trusted certificate and matching hostname. A TLS-terminating proxy must forward SSE (`/api/event`) streaming and the `Authorization` header, and redact `/auth/connect/<code>` from access logs.
- On Android 17, LAN origins require the near-device/local-network permission. Use the optional **Allow LAN** button when needed.
- Platform trust note: `SpeechRecognizer` and `TextToSpeech` are system or OEM-installed services. Voxsmith requests on-device recognition and offline voices through Android APIs, while service updates, settings, behavior, and any service-level network activity remain outside app control. Availability, latency, and Greek quality vary by device.

## Connect and run

1. Start or use an OpenCode v2.6.7 server exposed at an HTTPS origin. For evaluation, use a dedicated OpenCode test instance or profile and separate test credentials.
2. Pair from the OpenCode host:

   ```sh
   opencode pair --url https://your-origin
   ```

   It prints a one-time link shaped like `https://your-origin/auth/connect/<code>`. In Voxsmith, enter the HTTPS origin (`https://your-origin`) and the raw `<code>` suffix. Codes expire after 5 minutes and work once. Alternatively, enter the origin, username `opencode` (the default), and the server password. Press **Test & save** to verify and store the connection.
3. Open Voxsmith, connect, and choose voice language, speech rate, and the **Streaming responses** switch in **Settings** (the switch applies to the next call). Select a session row (title and directory are shown); selecting one opens the call screen. Recording begins only after you explicitly press **Start call**.
4. Speak while the call listens. The app posts a prompt, shows Waiting/Reconnecting states, reads the settled reply from history, and speaks the cleaned final text; when **Streaming responses** is on, eligible turns may begin speaking from confirmed snapshots before settlement as described above. Each turn completes before the next listen; multiple turns run in the same call. Tap the playback indicator during a call for current/latest turn details. Blank captures retry with bounded pacing, three consecutive empty captures auto-mute with an Unmute hint while call/audio remain active, and Mute/Unmute cancels capture and resumes listening. Actionable provider failures end the call immediately; recognizer and TTS waits are bounded.

### Mute, Stop speaking, and End

- **Mute** closes the microphone and keeps it muted until you tap **Unmute**; it does not stop or cancel current audio.
- **Stop speaking** stops local TTS playback immediately and suppresses any further speech for that turn. The call and its audio ownership stay active; if the remote turn is still busy, Voxsmith will not listen again until it is idle, pending audio has drained, and the 250 ms settling delay passes.
- Permission and question/form requests stay pending until you explicitly answer them or resolve them in OpenCode.
- **End** ends the call, as do genuine backgrounding or exit (not rotation or other configuration changes): capture, playback, turn observation, and call audio stop, and late updates are discarded. Rotation or other configuration changes keep the call and screen route; there is no background service or automatic microphone restart after process death. OpenCode may keep working on the server; Voxsmith never calls `/interrupt` and does not cancel remote work.

## Privacy

- Voxsmith has no telemetry, analytics, ads, accounts, or additional backend. It talks only to the OpenCode origin you configure and the platform speech services on the device; OpenCode and its configured model providers handle prompt and reply data under their own policies.
- Voxsmith includes no silent cloud speech fallback and bundles no speech models. It uses installed Android recognizer and TTS services as described in the platform trust note above.
- Speech-output cleaning is heuristic and limited to obvious markers; model prose can still read sensitive content aloud. Stored credentials are never passed to speech.
- Stored settings (origin, account, preferences, selected session ID, and credential) use app-private storage sealed with Keystore AES-GCM. Voxsmith stores no raw audio, keeps the transcript only in memory for the active call, and logs no secrets, pairing codes, credentials, or message contents. Playback indicator and turn timing details stay in memory only until the next non-blank prompt or call end, with no storage or telemetry. OpenCode retains server-side session history.
- Use separate test credentials for field testing and keep personal OpenCode servers isolated.

## Build and install

Prerequisites: JDK 21 (`JAVA_HOME`), Android SDK Platform 37.0 stable with Build-Tools installed, and `ANDROID_HOME`/`ANDROID_SDK_ROOT` or `local.properties` pointing to the SDK. Use the Gradle wrapper.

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

Confirm the target device/serial before installing. `-r` preserves the app identity and encrypted settings; do not uninstall Voxsmith or clear its app data/settings when updating.

APK path: `app/build/outputs/apk/debug/app-debug.apk`.

### Tests and checks

```sh
VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --rerun-tasks
```

- For instrumentation, use the safe serial-scoped disposable-emulator steps in [docs/testing.md](docs/testing.md). A disposable AOSP image without speech services exercises the missing-engine fail-closed checks; instrumentation also covers UI session selection, CallScreen synthetic control states, and API 37 emulator-only real `AudioManager` acquire/select/release/reacquire without playing audio or recording. Real speech, audio routes, and telephony need a physical device as listed in [docs/testing.md](docs/testing.md).
- Use a disposable emulator for instrumentation, which can uninstall the app and clear app data. Enter synthetic data only; `adb` logs shell input, so never enter secrets through adb or while capturing logcat.
- `VOXSMITH_INTEGRATION=1` enables the opt-in isolated loopback OpenCode 2.6.7 test with a deterministic fake provider and fake speech/audio. It requires `opencode` 2.6.7 on `PATH`.
- Run these on your setup and record the results in [docs/testing.md](docs/testing.md).

## Limitations

- OpenCode support targets the experimental v2.6.7 API; behavior may change with other server versions.
- HTTPS origin required. Android 17 LAN access requires the runtime permission and explicit user action.
- Speech requires installed on-device languages (`en-US`, `en-GB`, `el-GR`) and offline TTS voices; quality and availability depend on the device/OEM services.
- Prompts are text-only. Inbox, wait, and full-state re-fetch are not part of this release.
- Turn settlement uses bounded message-history lookup; a prompt outside fetched pages fails confirmation. Another user message arriving mid-turn causes an explicit failure.
- **Streaming responses** applies to the next call and is limited to confirmed snapshots on verified OpenCode v2.6.7 with a single unambiguous step and a live zero-tool selection; other servers and normal tool-capable sessions wait for completion, including turns that ultimately use no tool. The final transcript is authoritative; conflicting earlier speech may be suppressed for remaining audio, but audio already played cannot be retracted.
- Permissions offer only `once` and `reject`, and requests may also be resolved in OpenCode. Forms support one simple visible string field; all other forms must be completed in OpenCode. Unsupported requests can block a turn until resolved there.
- **Mute** closes the microphone until Unmute without cancelling audio; **Stop speaking** stops local playback and suppresses further speech for the turn, waiting for remote idle and the 250 ms settle before listening again. **End** leaves server work running and discards late updates; Voxsmith never cancels remote work. No local turn intent is persisted and reconnect never resubmits a prompt.

## License and notices

Voxsmith is released under the [MIT License](LICENSE). Bundled dependency notices are included in the app at [third-party notices](app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt) and [Apache License 2.0](app/src/main/assets/licenses/APACHE-2.0.txt).

## Documentation

- [Architecture](docs/architecture.md)
- [Protocol contract](docs/protocol.md)
- [Testing and manual field checks](docs/testing.md)
- [Roadmap](docs/roadmap.md)
- [Agent guide](AGENTS.md)
