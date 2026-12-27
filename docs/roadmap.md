# Voxsmith Roadmap

Voxsmith v0.4.2 (versionCode 6) builds on the v0.4.1 workflow: one native Android app, one explicit HTTPS OpenCode v2.6.7 origin, installed on-device/offline platform speech, text prompts, durable final replies, explicit permission/form replies, confirmed-snapshot **Streaming responses**, optional default-off **Natural interruption**, optional default-off **Background conversations**, default-on **Automatic microphone mute** (off mode uses capped retry backoff), default-on **Call sound effects**, and an extended call diagnostic dialog. Design, protocol, privacy, and evidence boundaries live in [architecture.md](architecture.md), [protocol.md](protocol.md), and [testing.md](testing.md); this page tracks milestones. See [testing.md](testing.md#v042-verification-status) for v0.4.2 verification and its limits, including final-APK physical checks, forced fallback, and both Bluetooth profiles; v0.4.1 verification status is historical in [testing.md](testing.md#v041-verification-status) (automated/install recorded; physical A–F incomplete with partial user observations for A and D only, no full acceptance); v0.4.0 verification is historical only ([testing.md](testing.md#v040-verification-status)).

## v0.4.2 scope

- Bluetooth call-headset route confirmation and recovery (no wire-protocol or permission changes): with the headset explicitly selected from **Audio** (not system/default), wait up to 3 seconds after idle for Android to confirm it before playback, and make one mid-playback recovery attempt per reply for up to 3 seconds when Android falls back while that same headset remains available; resume the same player only after same-device confirmation without replay. Real route removal, focus loss, privacy pause, manual **Stop speaking**/**End**, and failed recovery must not trigger automatic playback. Details are in [architecture.md](architecture.md).
- Extend optional, local, default-off **Natural interruption** (same setting, no extra permissions): built-in earpiece/speaker routes need no explicit selection; compatible Bluetooth SCO/LE call headsets work only when explicitly selected from **Audio** (not system/default) with unambiguous playback/capture endpoints, separate pinned playback/input IDs (which may differ), and a matching headset microphone—reject missing, mismatched, or ambiguous inputs and never use the phone microphone for Bluetooth. A2DP-only, wired, USB, and other unsupported routes remain ineligible; manual **Stop speaking** remains available when monitoring is unavailable, muted, ineligible, or fails. No interruption, timing, or echo-removal guarantees; car kits are not supported or tested (some may report as SCO; do not test in a vehicle). Details are in [architecture.md](architecture.md#natural-interruption-introduced-v030-default-off).

## v0.4.1 scope (historical; versionCode 5; partial physical verification)

- Add encrypted, independent, default-on **Automatic microphone mute** and **Call sound effects** preferences that apply to the next call, plus version 0.4.1/versionCode 5; the OpenCode v2.6.7 wire protocol is unchanged.
- Fix silence handling in `Conversation.runCallLoop` (three consecutive blank results, not an inactivity timer): automatic mute on (default) keeps the existing three-blank auto-mute with Unmute hint and active call; off keeps the call unmuted and automatically restarts listening with capped backoff after each blank capture while the call is active. Behavior, safeguards, consecutive retry-streak bounds, and trade-offs are in [architecture.md](architecture.md#automatic-microphone-mute-call-diagnostics-and-call-sound-effects-v041-default-on).
- Extend the existing call diagnostic dialog with fixed categories/preferences, latest reason, cumulative restart count, and last-failure recoverability in memory, and add **Call sound effects** for controllable Compose call-screen clicks with no Voxsmith earcons. Provider/Android tone limits, API references, and no-global-setting details are in [architecture.md](architecture.md#automatic-microphone-mute-call-diagnostics-and-call-sound-effects-v041-default-on).
- Verification: v0.4.1 automated/install results are recorded in [testing.md](testing.md#v041-verification-status); **physical A–F are incomplete and no physical acceptance is claimed.** The user reported partial observations only: with automatic mute off, prolonged silence did not mute the call (A); listening/waiting tones persisted regardless of the sound-effects setting (D), with no exact tone source attributed. Historical v0.4.0 results remain A/B user-confirmed and C–I skipped.

## v0.4.0 scope (historical; partial physical verification)

- Add encrypted, default-off **Background conversations**, independent of **Natural interruption** and applied to the next call: off keeps the foreground-only lifecycle; on keeps an explicitly started call running through Home/lock with continuing call behavior and ongoing notification status and **Mute**, unlock + **Unmute**, and **End** controls. Start stays visible-UI-only with microphone and notification permission; usable controls are Voxsmith policy (not a universal Android requirement) with an explicit one-call **Foreground only** fallback.
- Run the call through one main-confined `VoxViewModel` (`VoxOwners` handle + token lease) and a nonexported `CallService` (`microphone|mediaPlayback` only, explicit `startService()` promotion); end on **End**, Android 14+ notification dismissal, Recents removal, hard loss, or system/process stop with no automatic restart. Add no phone/Telecom permissions, phone-call type, app-owned wake lock, or process-death restore.
- Preserve existing audio/routing, streaming, speech-provider, blank-capture/auto-mute, queue, reconciliation, and retry behavior; transient audio-focus/phone-mode interruption pauses capture/monitor, stops local speech, releases audio, and requires explicit in-app **Resume audio** (hard loss or mic block can end the call). Existing details and platform limits remain in [architecture.md](architecture.md).
- Verification: automated results and historical field-test status are recorded in [testing.md](testing.md#v040-verification-status); physical verification was partial (A and B user-confirmed, C–I explicitly skipped), with no full acceptance. v0.4.0 scope is retained as historical behavior superseded where noted by v0.4.1 and v0.4.2.

## v0.3.0 scope (historical; physical acceptance pending)

Historical v0.3.0 scope; its results in [testing.md](testing.md#v030-verification-status) are historical only, with C4 and E–J skipped.

- Add optional **Natural interruption**, default off for fresh, legacy, and reset settings, encrypted with existing preferences, and applied to the next call. Disabled behavior and manual **Stop speaking** remain unchanged.
- Support enabled interruption only on active, unmuted built-in earpiece/speaker routes (select **Phone** or **Speaker** in the active call); wired/Bluetooth/car/USB and unsupported devices remain half-duplex manual. Preserve call-scoped focus, route, foreground, and rotation lifecycle. Not every provider or route works.
- Add the local playback-only echo-aware monitor, RAM-only resampled reference/capture with zeroing, 800 ms chronological pre-roll (masked frames kept as silence) within a 30 s cap, capture released before PFD hand-off to installed on-device recognition, correlation echo masking during the first 400 ms after the provisional pause, a narrow brief-word evidence path (short words are still frequently missed; gate details in [architecture.md](architecture.md)), one-positive whole-response stop, original transcript at idle, and one in-memory queued follow-up posted once after prior-turn completion and read-only checks (non-atomic; v2.6.7 `steer` races remain). Blank, local-rejection, and transcript/echo-veto candidates resume the same player with bounded attempts; insufficient buffered-read evidence (`AUDIO_NOT_READ`) downgrades to manual half-duplex for the rest of the current call until a new call. **End**, background/exit, audio loss, or error drops pending text; Stop cannot revoke an accepted follow-up. No separate VAD/model, no POST retry, no `/interrupt`.
- Preserve all v0.2.0 call, streaming, permission/form, and privacy behavior.
- Verification: automated results and historical field-test status are recorded in [testing.md](testing.md#v030-verification-status); physical acceptance remained pending. Design targets of 300–500 ms interruption response and <100 ms local cancellation are goals, not claims. Host eSpeak NG experiment details/limits are historical in [testing.md](testing.md).

## v0.3.0 field milestones (historical)

- Recorded: v0.3.0 automated checks and historical partial field-test status are in [testing.md](testing.md#v030-verification-status); physical acceptance remained pending, with C4 and E–J skipped.
- Historical manual **A–J** scope (physical Android 13–17 with local `en-US`/`en-GB`/`el-GR`): A, B, C1–C3, and D were recorded on the segmented diagnostic field build; C4 and E–J (short words, first words/Greek, rotation, mute, cleanup, disabled/unsupported) were skipped in that v0.3.0 round. See [testing.md](testing.md#v030-verification-status) for the recorded evidence and limits.
- Historical physical checks used an Android 13–17 phone with built-in earpiece/speaker/mic, including a Samsung SM-S916B (API 37, SM8550) with Google Android System Intelligence `AiAiSpeechRecognitionService` configured; recorded results are in [testing.md](testing.md#v030-verification-status).
- Keep v0.2.0 physical field coverage for local speech, audio routes, telephony, screen lock/background, and route loss; AOSP emulators cannot cover those.

## Next candidates

- Current v0.4.2 verification and its limits are in [testing.md](testing.md#v042-verification-status). Historical v0.4.1 A–F checks ([testing.md](testing.md#v041-verification-status); automated/install recorded, only partial user observations for A and D, no acceptance claimed) and v0.4.0 C–I reruns remain separate and optional.
- UI/accessibility polish and clearer state messaging for connecting, reconnecting, waiting, permission/form prompts, audio-route changes, and interruption fallback/unsupported states.
- Evaluate an explicit remote interrupt action separate from End call, with clear confirmation and server-process limitations.
- Evaluate richer permission/form support after protocol compatibility and privacy review.

## v0.2.0 baseline (historical scope)

- Native Kotlin, single `:app`, Compose Material 3, Android 13+ (target 37); HTTPS-only OpenCode v2.6.7 connection with encrypted settings and no raw-audio storage.
- Explicit **Start call**, multi-turn calls, Mute, manual **Stop speaking**, routes, End/background cleanup, streaming default-on, durable history settlement, explicit permissions/forms, and no `/interrupt`.
- Historical v0.2.0 verification and measurements remain in [testing.md](testing.md).

## Deferred or excluded for now

- Inbox, `/api/experimental/session/{id}/wait`, full-state re-fetch on reconnect, unbounded history search, custom client options, and `always` permission decisions.
- Form deletion/cancellation, form-state recovery, multi-field or conditional forms, and automatic replies.
- Local turn persistence and unbounded/full history pagination.
- Bundled speech models, separate VAD, cloud speech fallback, telemetry, extra backend services, and Android versions below 13.
- Natural interruption outside built-in earpiece/speaker routes and explicitly selected compatible Bluetooth call (SCO/LE) headsets with unambiguous matching headset microphones (A2DP-only, wired, USB, and other unsupported routes remain excluded; car kits are not supported or tested—some may report as SCO, so do not test in a vehicle), or model/native dependencies (WebRTC VAD/APM, Silero, ML Kit beta) beyond the evaluation table in [architecture.md](architecture.md).
- Always-on or automatically started/restored calls, background- or notification-triggered call starts, boot/process-death resumption, phone-call/Telecom integration or phone permissions, wake locks/battery-exemption tricks, notification content such as prompts/replies/transcripts, and Android versions below 13. Automatic microphone mute retries only within an explicitly started active call and never starts or restores a call.
- Global/system volume or sound-setting changes, accessibility-service interference, unsupported `SpeechRecognizer` extras to chase provider tones, or audio-engine replacement for v0.4.1 sound effects.
- Streaming beyond confirmed snapshot/tool-free conditions, raw SSE delta speech, remote configuration changes, `/interrupt`, prompt POST retries or persistent queues, latency guarantees, or any affiliation with Anomaly or OpenCode.

New work should update [protocol.md](protocol.md), [architecture.md](architecture.md), and [testing.md](testing.md), with independent verification before release.
