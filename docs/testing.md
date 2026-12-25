# Testing and Manual Field Checks

This guide describes how to verify Voxsmith v0.2.0. Record device, Android version, installed speech services, OpenCode version, build/commit, commands, and results. Do not treat earlier v0.1.0 physical results as acceptance of this build.

## v0.2.0 verification status

Independently verified orientation/diagnostics milestone on JDK 21 with a clean Gradle build: **220 ordinary + 2 opt-in isolated OpenCode v2.6.7 = 222 JVM/integration tests passed** (zero skips when opted in), **38 instrumentation tests passed on a disposable API 37 emulator** (**260 total, 48 new over 212**), and **`lintDebug` clean**. No physical-device sign-off was performed. The same listening regression reproduced the original unconditional-stop bug on the previous APK before the fix (same ViewModel/session, call inactive); new coverage includes `ActivityScenario.recreate` and actual orientation, real emulator call audio/speaker selection, controlled voice/network adapters including dialog retention, and background/End checks (no actual audibility).

## Prerequisites

- JDK 21 on `JAVA_HOME`.
- Android SDK Platform 37.0 stable and matching Build-Tools; point `ANDROID_HOME`/`ANDROID_SDK_ROOT` or `local.properties` at the SDK.
- Use the included Gradle wrapper (`./gradlew`; `gradlew.bat` on Windows).
- Physical Android 13+ device with local speech services for field checks; disposable API 37 AOSP emulator for instrumentation. Instrumentation can uninstall the app and clear app data; use synthetic data only. Never enter secrets through `adb` or while capturing logcat because `adb` logs shell input.
- OpenCode v2.6.7 on `PATH` for the optional isolated integration.

## Build and automated checks

```sh
./gradlew clean
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
./gradlew assembleDebugAndroidTest
```

- `clean` removes build outputs.
- `testDebugUnitTest` runs JVM unit tests covering configuration and connection rules, conversation behavior, network client behavior (loopback MockWebServer), voice policy, deterministic speech preparation/chunk/queue coverage, streaming preview and invalidation rules, Stop/End invalidation, and timeout/failure paths. It includes the deterministic `StreamingBenchmarkTest` and skips the opt-in isolated OpenCode integration unless enabled.
- `lintDebug` runs Android lint and fails on configured issues.
- `assembleDebug` builds `app/build/outputs/apk/debug/app-debug.apk`.
- `assembleDebugAndroidTest` builds `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` for the explicit instrumentation flow below.

### Deterministic JVM streaming benchmark (original streaming measurements)

The figures below are the original streaming benchmark, not device latency.

`StreamingBenchmarkTest` (included in `testDebugUnitTest`) runs `streamingAndSettledRunsProduceDeterministicMetrics` in `kotlinx-coroutines-test` virtual time with no wall-clock sleeps, network, TTS, or player. It runs paired settled (`streaming = false`) and streaming (`streaming = true`) cases across short, medium, ~2,000-character, and >5,000-character replies; normal, slow, and fast provider cadence; playback rates 0.5/1/2; delayed first text; a mid-turn provider pause; slow synthesis/fast playback combinations; and preview-blocked/tool fallback turns.

The provider schedule is an idealized zero-transport simulation: eligible previews are sampled on 350 ms read ticks starting at `t=0` and expose a changed non-blank snapshot only on the next tick (previous-tick confirmation). Provider completion stays exact at last token + `finishMs`, not tick-aligned, and the fastest cases have no confirmed preview snapshot before completion. Per-chunk synthesis/playback durations use per-character model delays `ceil(chars * synthMsPerChar)` and `ceil(chars * playMsPerChar / rate)` (rate affects playback only), not real Android/TTS delays. It asserts preview scheduling and exact once-only prepared speech, queue depth at most two, early playback only for eligible streaming cases (settled and no-preview fallback must not start before `Finished`), silent gaps between played chunks, that playback gaps never reopen the microphone, resume only after final audio plus the 250 ms acoustic settle, and call-audio retention.

`benchmarkCases()` defines 13 cases in this order: `short`, `about500_normal_rate05`, `about2000`, `over5000`, `slow_provider`, `fast_provider`, `delayed_first_normal_rate2`, `mid_turn_pause`, `tool_fallback_no_previews`, `slow_provider_fast_playback_slow_synth`, `fast_provider_slow_playback`, `fast_provider_fast_playback`, `slow_provider_slow_playback`; each is run first with mode `0` (settled/streaming off) and then mode `1` (streaming on). Rows are written to `<system-out>` of `app/build/test-results/testDebugUnitTest/TEST-com.smithofbits.voxsmith.core.StreamingBenchmarkTest.xml` under the broader `app/build/test-results/testDebugUnitTest/TEST-*.xml` result set. Reproduce with:

```sh
./gradlew testDebugUnitTest --rerun-tasks --tests 'com.smithofbits.voxsmith.core.StreamingBenchmarkTest'
```

Each comma-separated row has 16 numeric virtual-time columns: case index; mode (`0` settled, `1` streaming); prepared chars; chunks; `firstText` (modeled first available text time: provider first-token offset for preview cases, `Finished` time for the no-preview case; not the delayed confirmation tick); `firstSegment`; `firstSynth`; `firstAudio`; `firstPlay`; `finalAudio` (last simulated play completion); `providerFinished` (last token + `finishMs`); `playbackSpan` (`finalAudio - firstPlay`); `totalGaps` (sum of silent intervals between consecutive played chunks); `resumeListening`; `settleTail` (`resumeListening - finalAudio`); `maxLiveChunks`. Times are virtual milliseconds from each case's start.

Selected rows from the observed XML (`firstPlay` and `resumeListening` columns show off -> on; `totalGaps` is the streaming/on value):

| Case | chars | providerFinished ms | firstPlay off -> on ms | totalGaps (streaming) ms | resumeListening off -> on ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| short | 28 | 140 | 252 -> 252 | 0 | 782 -> 782 |
| normal (about500_normal_rate05) | 559 | 1460 | 3696 -> 1606 | 0 | 15126 -> 13036 |
| normal (about2000) | 2099 | 6180 | 8420 -> 1606 | 1690 | 29660 -> 24536 |
| long (over5000) | 5179 | 9740 | 11980 -> 2166 | 0 | 64020 -> 54206 |
| slow (slow_provider) | 2099 | 33620 | 35860 -> 3356 | 11234 | 57100 -> 35830 |
| fast (fast_provider) | 2099 | 680 | 2920 -> 2920 | 0 | 24160 -> 24160 |
| delayed first | 2099 | 7910 | 10150 -> 3356 | 1260 | 20895 -> 15361 |
| mid-turn pause | 2099 | 9110 | 11350 -> 1606 | 2044 | 32590 -> 24890 |
| no-preview control (tool_fallback_no_previews) | 1539 | 3000 | 5240 -> 5240 | 0 | 20880 -> 20880 |

Across the XML's 26 rows (13 cases × 2 modes), `maxLiveChunks` is 1–2 and `settleTail` is 250 ms; fastest cases have no pre-finish snapshot and their streaming first play equals settled. These virtual-time numbers model sequencing and confirmation only, not Android device latency or audibility.

### Timing fields and evidence limits

`TurnTiming` records absolute monotonic nanosecond timestamps in lightweight numeric fields only; missing marks remain unset. It performs no logging, telemetry, or message/text/secret/payload capture. The active-call playback indicator displays current/latest turn timing and evidence in memory only; it does not store raw metadata. Indicator times are relative to `SUBMIT` (when the prompt POST begins), while benchmark rows use virtual case start and integration rows use `END_SPEECH` origin; do not compare them directly. An Android audio-start/player callback marks player start, not audibility: silent instrumentation and virtual-time benchmarks do not prove that sound was audible or routed correctly. Physical checks must listen and judge audible behavior.

### Instrumentation tests

Instrumentation can uninstall the app and clear app data. Target only a **verified disposable API 37 AVD**; never an attached personal phone. Avoid unscoped `connectedDebugAndroidTest` while a phone is attached because the Gradle task can install/clear data on all connected devices. If you use `connectedDebugAndroidTest`, first disconnect personal devices and confirm only the disposable emulator is attached; otherwise use the explicit serial flow below.

First verify the serial is the intended disposable AVD (stop if it is not):

```sh
adb devices -l
adb -s emulator-5554 emu avd name
adb -s emulator-5554 shell getprop ro.build.version.sdk
```

Then build, install both APKs with `-r` on that serial, and run instrumentation:

```sh
./gradlew assembleDebug assembleDebugAndroidTest
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w -r com.smithofbits.voxsmith.test/androidx.test.runner.AndroidJUnitRunner
```

Use synthetic data only; `adb` logs shell input, so keep secrets out of adb and logcat. A disposable AOSP image without speech recognition or TTS services exercises the missing-engine fail-closed checks; those checks skip when matching services exist. Instrumentation covers app-private encrypted config storage and Android Keystore AES-GCM behavior using isolated directories and aliases, missing-engine failure paths, UI session selection and CallScreen synthetic control states, and API 37 emulator-only checks (skipped elsewhere): real `AudioManager` acquire/route-select/release/reacquire without playing/recording, idle-mode recovery before playback, silent `MediaPlayer` playback, release-before-start cancellation, silent multi-player chunk sequencing with per-chunk route checks, route rejection, invalid sink sizes, and player/descriptor cleanup. Instrumented speech tests also cover English/Greek cleanup, long prepared replies/chunk reassembly, and silent multi-chunk queue sequencing/cleanup. These silent checks do not establish audibility, real TTS voice output, or physical-device behavior. AOSP images lack real speech services, telephony, Bluetooth/car audio, and realistic route/lock behavior; use physical devices for voice and call field checks. Record each instrumentation result on your setup.

### Opt-in isolated OpenCode integration

```sh
VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --rerun-tasks
```

Requires OpenCode 2.6.7 available as `opencode` on `PATH`. With `VOXSMITH_INTEGRATION` unset, the tests are skipped. Each run uses only loopback servers, disposable temporary directories/XDG/HOME/database/cwd, a deterministic fake local OpenAI-compatible provider, synthetic sessions/fixtures, and synthetic input/output/audio; never use a real account or host, and make no remote configuration writes.

- The baseline two-turn test verifies server info, synthetic session listing/directory, prompt IDs, message history ordering, `succeeded` idle outcomes, prepared/spoken replies, and call-audio acquire/release.
- `streamingToggleAndToolControlAgainstIsolatedOpenCode` runs five timed cases in this order on the same artificial 2036-character synthetic reply split into 11 provider frames spaced 180 ms apart, with a synthetic speech adapter adding 25 ms synthesis plus 80 ms playback per chunk (no real audio): (1) tools-disabled, streaming off; (2) tools-disabled, streaming on; (3) tool-enabled read-fixture, streaming off; (4) tool-enabled read-fixture, streaming on; (5) available-tools-but-unused, streaming on. The read-fixture cases execute only a synthetic `read` on a fixture inside the isolated temp cwd; the unused-tools case keeps default tools available but returns a non-tool reply and must remain blocked from early speech. Assertions check exact prepared reply/chunks, early playback only for eligible tool-free streaming, tool-step role/finish markers, fixture output returned only in the second tool request, interim/tool/fixture content never spoken, queue depth, call-audio retention, idle settlement, and resume after final playback plus settle.
- Each run writes five space-separated wall-clock timing rows to `<system-out>` of `app/build/test-results/testDebugUnitTest/TEST-com.smithofbits.voxsmith.integration.ConversationOpenCodeIntegrationTest.xml` (`TEST-*.xml` result set), in the five-case order above. Reproduce with `VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --rerun-tasks` (optionally adding `--tests 'com.smithofbits.voxsmith.integration.ConversationOpenCodeIntegrationTest'`).
- Each timing row has 17 numeric columns. Columns 1–13 are integer-millisecond offsets from `END_SPEECH`: (1) `endSpeech` origin (`0`), (2) `result`, (3) `submit`, (4) provider first text, (5) client first text (may reflect interim assistant text on tool runs), (6) `firstSegment`, (7) `firstSynth`, (8) `firstAudio`, (9) `firstPlay`, (10) provider completion, (11) client `final`, (12) `lastPlay`, (13) `resume`. For tool cases, columns 4 and 10 refer to the **final** provider step (the second request after the tool result). Columns 14–17 are: (14) playback span `lastPlay - firstPlay` ms; (15) first-play gap `firstPlay - providerCompletion` ms (negative means early); (16) maximum live speech chunks; (17) sum of silent gaps between simulated chunk plays in ms. Client audio/play marks come from the simulated speech adapter (25 ms synthesis, 80 ms playback per chunk) with `System.nanoTime`; first-play/player-start is not audibility or Android device timing.
- Pre-change baseline (recorded before the timing/preview change, using the same 2036-character synthetic reply with 11 frames spaced 180 ms apart and 25 ms synth + 80 ms play per chunk): three runs measured first-play at 1883/1882/1886 ms versus provider completion at 1831/1830/1830 ms (52–56 ms after completion). Treat these strictly as pre-change baseline figures, not as current-build timing or acceptance.

#### Post-change isolated timing (original streaming measurements, 5 verified runs)

Independently verified on v0.2.0 default-on code with JDK 21 and local OpenCode 2.6.7: four targeted runs with `VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --tests '*ConversationOpenCodeIntegrationTest.streamingToggleAndToolControlAgainstIsolatedOpenCode' --rerun`, plus one full integration-enabled run with `VOXSMITH_INTEGRATION=1 ./gradlew testDebugUnitTest --rerun-tasks`.

Per-case componentwise medians in ms (not necessarily from the same run); brackets show the observed `[min..max]` for first play:

| Case | First play median [min..max] ms | Provider end median ms | Play - end median ms | Client final median ms | Last play median ms | Mic resume median ms | Total silent gaps |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| no-tools off | 1926 [1872..1990] | 1859 | +62 | 1881 | 2250 | 2502 | 1 |
| no-tools on | 427 [422..444] | 1821 | -1393 | 1840 | 2019 | 2270 | 1104 |
| synthetic read off | 1891 [1887..1998] | 1847 | +42 | 1863 | 2213 | 2465 | 0 |
| synthetic read on | 1893 [1882..1993] | 1851 | +41 | 1864 | 2215 | 2466 | 1 |
| available-tools unused on | 1856 [1855..1914] | 1816 | +40 | 1828 | 2178 | 2429 | 0 |

- No-tools on medians for provider first / client first / first segment / synth / audio / play: **20 / 40 / 402 / 402 / 427 / 427 ms**.
- Paired first-play improvement (off minus on): median **1498 ms**, range **1448–1563 ms**. No-tools-on first play preceded provider completion in **5/5 runs**; no early playback occurred in controls (no-tools off, synthetic read off/on, available-tools unused on).
- Peak live speech depth was **2** in all cases; microphone resumed **250–254 ms** after last play completion across runs.
- Fixed five-case order; startup/warmup and host timing variation remain, and the first three runs overlapped emulator checks. Small n: use componentwise medians and min–max ranges, not percentiles. These are JVM loopback/simulated-player measurements (a faster-than-human simulated player creates the silent gaps), not Android device timings or proof of audibility.

## Manual field checks (physical device)

Prioritize a physical Android 13–17 phone: run English (`en-US`/`en-GB`) and Greek (`el-GR`) local speech, wired/earpiece/speaker and Bluetooth headset/car-mic routes, incoming calls, screen lock/background, and route loss before broader UI or edge-case checks. Prepare a dedicated OpenCode v2.6.7 test instance/profile with separate test credentials and an HTTPS origin. Build/install the current v0.2.0 debug APK; use an explicit serial for `adb` when other devices may be attached. Capture logs safely; keep secrets out of adb input and logcat and avoid printing prompts, replies, headers, or payloads. The active-call playback indicator shows current/latest turn timing and evidence (not proof of audibility); judge playback audibility by listening, not by assuming player-start evidence.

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
- Interrupt playback manually with **Stop speaking**; verify immediate silence, the call stays active with call audio held, and the microphone stays closed until any active remote turn reaches durable idle plus drain/settle before a subsequent reply can be spoken.
- Tap **End** and separately background (`onStop`); verify playback and capture stop, release clears the app's route request even if the communication mode was inactive, releases focus/routing/call mode, and a new call acquires and plays audibly again.

### 2. Speech pacing, cleanup, and data handling

- Verify empty captures use bounded pacing: about 500 ms after the first, 1 s after the second. Three consecutive empty captures auto-mute the microphone with a hint to Unmute while the call and call audio remain active. Mute closes the microphone until Unmute; Unmute resets retry state and resumes listening at the allowed point. Verify an actionable speech-provider `VoiceFailure` terminates the call immediately. If recognition times out, check the error shown. Automated tests use simulated synthesis and playback to verify operation timeouts and failures.
- Verify a 250 ms settling delay follows playback before listening resumes, and confirm multiple automatic turns run in one call with the active transcript retaining the latest 100 lines.
- Verify heuristic speech cleaning omits Markdown markers, code, and URLs while retaining useful label text and prose, and confirm stored credentials are never passed to speech. Remember prose cleaning is heuristic and model replies can still contain sensitive content that is spoken aloud.
- Confirm no raw audio or prepared speech text is stored; the transcript exists only in memory during the active call (latest 100 lines, full reply lines not shortened for speech) and clears at call end, encrypted settings/selection metadata are sealed with Keystore AES-GCM, and server session history remains on OpenCode. Confirm logs omit secrets, codes, credentials, and message text.

**Long-reply chunked speech checklist (physical device; repeat for English and Greek):**

- Automated tests cover raw replies over 32768 characters, chunk limits, Stop/End invalidation, and timeout/failure paths. On device, use a reply with ten distinct numbered spoken items and an identifiable ending after more than 1200 characters of speakable text; verify all ten items and the ending are spoken once, in order, without truncation.
- If practical, run a separate reply with more than 4000 characters of speakable text and a distinct ending; listen for the complete reply without truncation.
- Include Markdown markers, a fenced code block, a URL, and a Markdown link with useful label text; verify markers, code, and URL are omitted while the label and surrounding speech are retained.
- Switch audio routes before and during the reply; listen for audible continuity on the selected route and confirm the microphone does not activate unintentionally until playback finishes (or Stop) and the 250 ms settle passes.
- Tap **Stop speaking** during playback, and separately **End**/background (`onStop`) during playback: verify immediate silence, no late remainder is spoken, **Stop** leaves the call and audio active while keeping the microphone closed until the remote turn is idle and drain/settle complete, **End** releases call audio, and a new call works afterward.

### 3. Streaming responses and turn control (v0.2.0)

Do not assume the current/default **Streaming responses** value and do not claim earlier-build acceptance. Set the switch explicitly in **Settings** before each call; it applies to the next call. Do not modify remote OpenCode configuration, agents, or permissions for a field check.

- **Paired settings with short replies:** run streaming off and streaming on on separate calls and verify the complete short reply is spoken once, naturally, and without truncation. Off must wait for the durable settled reply. On may begin early only on an eligible tool-free turn; do not mistake ineligible waiting for a failure.
- **Known tool-free session (only if already available):** if an existing known tool-free session is available, compare streaming on (early speech permitted) with streaming off (settled speech only). Do not create or alter remote config or session permissions to force eligibility; if none exists, record eligible early-speech checks as untested/limited and continue with tools-enabled checks.
- **Tools-enabled must settle:** on a default tool-enabled session, including a turn that ends up calling no tool, verify no interim prose, tool output, or early words are spoken and that speech starts at or after durable `idle` settlement.
- **Long replies, both languages and modes:** use a synthetic reply with ten distinct numbered spoken items and a distinctive ending (>1200 speakable characters). Repeat for English (`en-US`/`en-GB`) and Greek (`el-GR`) under both streaming settings; verify all ten items and the ending are spoken once in order, with no truncation, duplication, or overwritten/conflicting audio after a later snapshot.
- **Speaker and Phone across gaps/routes:** during a long streaming reply with provider gaps or a deliberate pause (or a slow reply), switch between **Speaker** and **Phone** before, during, and after a gap. Verify audible output follows the selected route, gaps do not reopen the microphone or drop/truncate remaining speech, and route failure is explicit.
- **Mute:** during early playback or a gap, tap **Mute**. Verify the microphone stays closed until **Unmute**, buffered/current audio is not cancelled by mute, and listening resumes only at the allowed point.
- **Pending requests:** trigger a permission or simple form request while a streaming turn is running, muted, or after Stop. Verify it is surfaced and persists until explicitly answered/resolved in OpenCode, no automatic reply or `always` choice occurs, call audio remains held, and explicit reply or external resolution allows the turn to continue/settle. Unsupported forms direct completion in OpenCode.
- **Stop before/while remote generates, including gaps:** test Stop while waiting for first text and while the remote is still generating during playback or between chunks. Verify immediate local silence, no remaining/final speech for that turn, call and audio ownership stay active, and the microphone stays closed until the remote turn reaches durable idle plus drain/250 ms settle. Stop must not cancel remote work or call `/interrupt`; permission/form requests still surface; a subsequent turn then listens and speaks normally.
- **Subsequent turn and end/background:** after Stop, Mute/Unmute, pending requests, and route changes, verify the next turn works under the same call and check a new call uses the setting selected before it. Then tap **End** and separately background (`onStop`) during streaming, a gap, or stopped-wait: playback/capture stop immediately, late results/speech are discarded, call audio/focus/routing/mode are released, OpenCode may continue server-side, and a new call acquires audio and works.

### Playback indicator and lifecycle checks (physical device)

- **Phone rotation:** during listening, waiting, and speaking, rotate the phone; verify the call continues, the same screen route returns, and capture/playback/audio route remain active. A configuration change must not end the call.
- **Mute and route:** during a turn, tap the playback indicator to open its dialog, inspect it, then close it before toggling Mute/Unmute or switching audio routes; verify the call stays active, the indicator reflects the current/latest turn, and playback/capture follow the controls.
- **Long reply:** play a long reply; verify the indicator shows times since prompt submission (milliseconds under one second, seconds otherwise; missing times as unavailable), completed chunk count advances with playback completions (not queued/synthesized chunks), and details remain until the next non-blank prompt or call end.
- **Reopen and inspect:** tap to open, dismiss, and reopen the indicator; on an ordinary DeepSeek session with tools available, verify tool availability is not shown as execution evidence and execution is reported only from current prompt-anchored history (v2.6.7 assistant tool part state `running`/`completed` or `time.ran`).
- **Next turn and timing origin:** allow a blank capture (the indicator should not replace the current/latest turn), then submit a non-blank prompt; verify details update to the new turn. Do not compare indicator times (since `SUBMIT`) directly with benchmark/integration rows (virtual case start or `END_SPEECH` origin).
- **Background and End:** during listening/speaking, tap **End** and separately background the app; verify capture, playback, active turn observation/requests, and call audio stop, late updates are discarded, and a new call works. Rotation must not trigger this cleanup; no background service or process-death microphone restart should occur.

### 4. Connection, pairing, and LAN permission

- Verify plain HTTP origins are rejected and only explicit HTTPS origins connect. On a normal Android device, verify the origin uses a system-trusted certificate with a matching hostname.
- If TLS terminates at a proxy, verify the proxy forwards SSE (`/api/event`) streaming and the `Authorization` header, and redacts `/auth/connect/<code>` from access logs.
- Run `opencode pair --url https://<origin>`, enter the HTTPS origin plus the raw code suffix from `/auth/connect/<code>`, and press **Test & save**. Verify one successful redemption and explicit failure when the code is reused or expired.
- Verify password authentication with username `opencode` and **Test & save**; confirm stored origin/account/preferences/selection/credential are encrypted at rest and "forget"/clear settings removes stored data and the Keystore key.
- On Android 17+, enter a LAN HTTPS origin and use the optional **Allow LAN** button to request `ACCESS_LOCAL_NETWORK`. Verify granted access works and denial/revocation surfaces an error without a retry loop.

### 5. Session selection, call flow, and network hints

- Verify session rows show title and directory, paging loads more rows, and selecting a row opens the call screen. Verify recording starts only after pressing **Start call**, and multiple automatic turns run in the same call. Language, rate, and **Streaming responses** are chosen in Settings.
- Start a call, grant microphone permission, speak prompts, and verify each user line appears, Waiting/Reconnecting states behave, and final TTS reads the settled assistant text after the durable `idle` message. Settlement uses the last completed non-error final assistant message, excluding `tool-calls`, error, and content-filter finishes. When streaming is on, early speech may use only confirmed cumulative history snapshots for an eligible tool-free turn; raw SSE `session.text.delta` frames are never spoken, and tools-enabled turns wait for settlement.
- Verify raw `session.text.delta` frames are ignored for speech and trigger no history GET per delta; terminal/execution and permission/form SSE events act as reconciliation hints. Confirm prompt send validates acknowledgement `id`, `sessionID`, and `type == "user"`.
- After final playback completes, verify a 250 ms settling delay precedes listening again. Tap **Stop speaking** during playback or a gap while a turn is active: suppress remaining speech for that turn, stop local playback immediately, keep the call/audio active, and keep the microphone closed until the remote turn reaches durable idle and drain/250 ms settle complete. Stop never calls `/interrupt`; pending requests remain solvable.
- Tap **End**, and separately background the app (`onStop`): capture, playback, and turn observation stop, no late remainder or late update is spoken/shown, audio focus/routing/call mode are relinquished, and late server completion is discarded. Verify OpenCode may continue server-side and no `/interrupt` request is sent.
- Exercise Mute and audio route selection while a call is active. Confirm call audio is held through listening, turns, waiting, reconnecting, gaps, and speaking.

### 6. Permissions, forms, privacy, and limitations

- Trigger a permission request: verify action/resources/message are shown and only explicit `once` or `reject` replies are available; verify no automatic reply and no `always` option. Pending requests persist until answered or resolved in OpenCode, including while streaming, muted, or after Stop.
- Trigger a simple form with one visible string field (option choice or custom text): verify explicit reply works and the turn continues.
- Trigger an unsupported form: verify the app directs completion in another OpenCode client and keeps the turn pending until resolved there.
- Verify busy sessions, reconnect without prompt resubmission, bounded-history confirmation failure, another user message during a turn, and unsupported speech services produce clear errors.
- Confirm no telemetry, analytics, ads, accounts, or additional backend traffic; requests target only the configured OpenCode origin (aside from configured platform speech services). Report every command/check actually run; leave device-dependent failures or skipped checks explicit.
