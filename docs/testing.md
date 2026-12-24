# Testing and Manual Field Checks

This guide describes how to verify Voxsmith. Record device, Android version, installed speech services, OpenCode version, commands, and results.

## Prerequisites

- JDK 21 on `JAVA_HOME`.
- Android SDK Platform 37.0 stable and matching Build-Tools; point `ANDROID_HOME`/`ANDROID_SDK_ROOT` or `local.properties` at the SDK.
- Use the included Gradle wrapper (`./gradlew`; `gradlew.bat` on Windows).
- Physical Android 13+ device with local speech services for field checks; disposable API 37 AOSP emulator for instrumentation. Instrumentation can uninstall the app and clear app data; use synthetic data only. Never enter secrets through `adb` or while capturing logcat because `adb` logs shell input.

## Build and automated checks

```sh
./gradlew clean
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```

- `clean` removes build outputs.
- `testDebugUnitTest` runs JVM unit tests covering configuration and connection rules, conversation behavior, network client behavior (loopback MockWebServer), voice policy, and deterministic speech queue/chunk coverage, including Stop/End invalidation and timeout/failure paths. The opt-in loopback OpenCode test is skipped unless enabled.
- `lintDebug` runs Android lint and fails on configured issues.
- `assembleDebug` builds the debug APK at `app/build/outputs/apk/debug/app-debug.apk`; install it with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

### Instrumentation tests

Disconnect personal devices before running `connectedDebugAndroidTest`.

```sh
./gradlew connectedDebugAndroidTest
```

Run this against a connected API 37 emulator/device. Use a disposable emulator: instrumentation can uninstall the app and clear app data. Enter synthetic data only; `adb` logs shell input, so keep secrets out of adb and logcat. A disposable AOSP image without speech recognition or TTS services exercises the missing-engine fail-closed checks; those checks skip when matching services exist. Instrumentation covers app-private encrypted config storage and Android Keystore AES-GCM behavior using isolated directories and aliases, plus missing-engine failure paths. Additional instrumentation exercises UI session selection and CallScreen synthetic control states. An API 37 emulator-only instrumentation check exercises real `AudioManager` acquire/route-select/release/reacquire without playing audio or recording (it is skipped elsewhere). Additional API 37 emulator-only checks (skipped elsewhere) exercise actual idle mode after inactivity and recovery before playback, plus real `MediaPlayer` playback of an in-memory silent nine-second WAV across six seconds, release-before-start cancellation, silent multi-player chunk sequencing with per-chunk route checks, route rejection, invalid sink sizes, and player/descriptor cleanup. Instrumented speech tests also cover English/Greek cleanup, full prepared replies past raw/TTS limits, and chunk reassembly. These silent checks do not establish audibility, real TTS voice output, or physical-device behavior. AOSP emulator images lack real speech services, telephony, Bluetooth/car audio, and realistic route/lock behavior; use physical devices for voice and call field checks. Record each instrumentation result on your setup.

### Opt-in isolated OpenCode integration

```sh
VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --rerun-tasks
```

Requires OpenCode 2.6.7 available as `opencode` on `PATH`. The test starts a temporary isolated OpenCode server on loopback with its own temporary HOME/XDG directories and database, a deterministic fake loopback model provider, and fake speech input/output/audio. It creates a synthetic session, verifies session listing and directory, completes two turns, checks prompt IDs, message history ordering and `succeeded` idle outcomes, prepared/spoken replies, and call audio acquire/release. With `VOXSMITH_INTEGRATION` unset, the test is skipped, so use the command above for the opt-in run.

## Manual field checks (physical device)

Prioritize a physical Android 13–17 phone: run English (`en-US`/`en-GB`) and Greek (`el-GR`) local speech, wired/earpiece/speaker and Bluetooth headset/car-mic routes, incoming calls, screen lock/background, and route loss before broader UI or edge-case checks. Prepare a dedicated OpenCode v2.6.7 test instance/profile with separate test credentials and an HTTPS origin. Install the debug APK from `app/build/outputs/apk/debug/app-debug.apk`. Capture logs safely; keep secrets out of adb input and logcat because adb logs shell input, and use synthetic data on disposable emulators.

### 1. Physical voice and audio routes (highest priority)

- With local `SpeechRecognizer` and offline TTS installed for `en-US`, `en-GB`, and `el-GR`, choose language and speaking rate in **Settings**, then run recognition and playback for each language on the physical phone. Check English and Greek accuracy/latency and confirm the app reports an actionable error when a language or voice is missing; Voxsmith attempts no silent cloud speech fallback.
- Exercise wired headset, earpiece, speaker, Bluetooth headset, and car mic (where available): route selection, capture/playback after switching, and device add/remove. Android `SpeechRecognizer`/`TextToSpeech` are device/OEM services, so verify offline behavior and quality on the target device.
- Test an incoming phone call during listening and during playback, and test route loss/focus loss. Verify speech stops safely, a clear error/failure is shown, call audio resources are released, and a new call can start afterward.
- Test screen lock, Home, and backgrounding (`onStop`) during listening and speaking: capture and playback stop, late updates are dropped, and route/focus/call mode are released. Reopen the app and start a new call.

**Android 17 communication-route regression checklist (physical device):**

- Play a reply longer than 15 s and switch to **Speaker** mid-reply; verify audible speaker output through completion.
- Complete five consecutive replies, including one after a wait longer than 6 s; verify each reply is audible and routed correctly.
- Switch to **Phone** (earpiece) and back to **Speaker** during a call; verify audible behavior follows each selection through replies.
- Exercise **Mute** and **Unmute**; verify capture stops/resumes and replies remain audible.
- Interrupt playback manually with **Stop speaking**; verify immediate silence, the call stays active, and the next reply is audible.
- Tap **End** and separately background (`onStop`); verify playback and capture stop, release clears the app's route request even if the communication mode was inactive, releases focus/routing/call mode, and a new call acquires and plays audibly again.

### 2. Speech pacing, cleanup, and data handling

- Verify empty captures use bounded pacing: about 500 ms after the first, 1 s after the second. Three consecutive empty captures auto-mute the microphone with a hint to Unmute while the call and call audio remain active. Mute cancels capture; Unmute resets retry state and resumes listening. Verify an actionable speech-provider `VoiceFailure` terminates the call immediately. If recognition times out, check the error shown. Automated tests use simulated synthesis and playback to verify per-chunk timeouts and failures.
- Verify a 250 ms settling delay follows playback before listening resumes, and confirm multiple automatic turns run in one call with the active transcript retaining the latest 100 lines.
- Verify heuristic speech cleaning omits Markdown markers, code, and URLs while retaining useful label text and prose, and confirm stored credentials are never passed to speech. Remember prose cleaning is heuristic and model replies can still contain sensitive content that is spoken aloud.
- Confirm no raw audio or prepared speech text is stored; the transcript exists only in memory during the active call (latest 100 lines, full reply lines not shortened for speech) and clears at call end, encrypted settings/selection metadata are sealed with Keystore AES-GCM, and server session history remains on OpenCode. Confirm logs omit secrets, codes, credentials, and message text.

**Long-reply chunked speech checklist (physical device; repeat for English and Greek):**

- Automated tests cover raw replies over 32768 characters, chunk limits, Stop/End invalidation, and timeout/failure paths. On device, use a reply with ten distinct numbered spoken items and an identifiable ending after more than 1200 characters of speakable text; verify all ten items and the ending are spoken once, in order, without truncation.
- If practical, run a separate reply with more than 4000 characters of speakable text and a distinct ending; listen for the complete reply without truncation.
- Include Markdown markers, a fenced code block, a URL, and a Markdown link with useful label text; verify markers, code, and URL are omitted while the label and surrounding speech are retained.
- Switch audio routes before and during the reply; listen for audible continuity on the selected route and confirm the microphone does not activate unintentionally until playback finishes (or Stop) and the 250 ms settle passes.
- Tap **Stop speaking** during playback, and separately **End**/background (`onStop`) during playback; verify immediate silence, no late remainder is spoken, **Stop** leaves the call and audio active, **End** releases call audio, and a new call works afterward.

### 3. Connection, pairing, and LAN permission

- Verify plain HTTP origins are rejected and only explicit HTTPS origins connect. On a normal Android device, verify the origin uses a system-trusted certificate with a matching hostname.
- If TLS terminates at a proxy, verify the proxy forwards SSE (`/api/event`) streaming and the `Authorization` header, and redacts `/auth/connect/<code>` from access logs.
- Run `opencode pair --url https://<origin>`, enter the HTTPS origin plus the raw code suffix from `/auth/connect/<code>`, and press **Test & save**. Verify one successful redemption and explicit failure when the code is reused or expired.
- Verify password authentication with username `opencode` and **Test & save**; confirm stored origin/account/preferences/selection/credential are encrypted at rest and "forget"/clear settings removes stored data and the Keystore key.
- On Android 17+, enter a LAN HTTPS origin and use the optional **Allow LAN** button to request `ACCESS_LOCAL_NETWORK`. Verify granted access works and denial/revocation surfaces an error without a retry loop.

### 4. Session selection, call flow, and network hints

- Verify session rows show title and directory, paging loads more rows, and selecting a row opens the call screen. Verify recording starts only after pressing **Start call**, and multiple automatic turns run in the same call. Language and rate changes happen in Settings.
- Start a call, grant microphone permission, speak prompts, and verify each user line appears, Waiting/Reconnecting states behave, and final TTS reads the settled assistant text after the durable `idle` message. Settlement uses the last completed non-error final assistant message, excluding `tool-calls`, error, and content-filter finishes.
- Verify `session.text.delta` frames are ignored, never spoken, and trigger no history GET per delta; terminal/execution and permission/form SSE events act as reconciliation hints. Confirm prompt send validates acknowledgement `id`, `sessionID`, and `type == "user"`.
- After the final chunk completes or **Stop speaking** is tapped, verify a 250 ms settling delay precedes listening again. During playback, tap **Stop speaking**: playback stops, no late remainder is spoken, the call remains active, audio ownership stays held, and listening/waiting can continue.
- Tap **End**, and separately background the app (`onStop`): capture and playback stop, no late remainder is spoken, audio focus/routing/call mode are relinquished, and late server completion is discarded. Verify OpenCode may continue server-side and no `/interrupt` request is sent.
- Exercise Mute and audio route selection while a call is active. Confirm call audio is held through listening, turns, waiting, reconnecting, and speaking.

### 5. Permissions, forms, privacy, and limitations

- Trigger a permission request: verify action/resources/message are shown and only explicit `once` or `reject` replies are available; verify no automatic reply and no `always` option.
- Trigger a simple form with one visible string field (option choice or custom text): verify explicit reply works and the turn continues.
- Trigger an unsupported form: verify the app directs completion in another OpenCode client and keeps the turn pending until resolved there.
- Verify busy sessions, reconnect without prompt resubmission, bounded-history confirmation failure, another user message during a turn, and unsupported speech services produce clear errors.
- Confirm no telemetry, analytics, ads, accounts, or additional backend traffic; requests target only the configured OpenCode origin (aside from configured platform speech services). Report every command/check actually run; leave device-dependent failures or skipped checks explicit.
