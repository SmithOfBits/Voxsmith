# Voxsmith Roadmap

Voxsmith v0.3.0 builds on the v0.2.0 workflow: one native Android app, one explicit HTTPS OpenCode v2.6.7 origin, installed on-device/offline platform speech, text prompts, durable final replies, explicit permission/form replies, confirmed-snapshot **Streaming responses**, and optional default-off **Natural interruption** on built-in earpiece/speaker routes. Design, protocol, privacy, and evidence boundaries live in [architecture.md](architecture.md), [protocol.md](protocol.md), and [testing.md](testing.md); this page tracks milestones.

## v0.3.0 scope (physical acceptance pending)

- Add optional **Natural interruption**, default off for fresh, legacy, and reset settings, encrypted with existing preferences, and applied to the next call. Disabled behavior and manual **Stop speaking** remain unchanged.
- Support enabled interruption only on active, unmuted built-in earpiece/speaker routes (select **Phone** or **Speaker** in the active call); wired/Bluetooth/car/USB and unsupported devices remain half-duplex manual. Preserve call-scoped focus, route, foreground, and rotation lifecycle. Not every provider or route works.
- Add the local playback-only echo-aware monitor, RAM-only resampled reference/capture with zeroing, 800 ms chronological pre-roll (masked frames kept as silence) within a 30 s cap, capture released before PFD hand-off to installed on-device recognition, correlation echo masking during the first 400 ms after the provisional pause, a narrow brief-word evidence path (short words are still frequently missed; gate details in [architecture.md](architecture.md)), one-positive whole-response stop, original transcript at idle, and one in-memory queued follow-up posted once after prior-turn completion and read-only checks (non-atomic; v2.6.7 `steer` races remain). Blank, local-rejection, and transcript/echo-veto candidates resume the same player with bounded attempts; insufficient buffered-read evidence (`AUDIO_NOT_READ`) downgrades to manual half-duplex for the rest of the current call until a new call. **End**, background/exit, audio loss, or error drops pending text; Stop cannot revoke an accepted follow-up. No separate VAD/model, no POST retry, no `/interrupt`.
- Preserve all v0.2.0 call, streaming, permission/form, and privacy behavior.
- Verification: automated results and current physical field-test status are recorded in [testing.md](testing.md#v030-verification-status); overall physical acceptance remains pending. Design targets of 300–500 ms interruption response and <100 ms local cancellation are goals, not claims. Host eSpeak NG experiment details/limits are historical in [testing.md](testing.md).

## v0.3.0 field milestones

- Recorded: v0.3.0 automated checks and current field-test status are in [testing.md](testing.md#v030-verification-status); overall physical acceptance remains pending.
- Validate manual **A–J** checks on physical Android 13–17 with local `en-US`/`en-GB`/`el-GR`; see [testing.md](testing.md#v030-verification-status) for current progress and evidence. Set Natural interruption in Settings before each call and choose Phone/Speaker in the active call; cover earpiece, speaker, false triggers at normal/elevated call volume, >=5 repeats, short words, first words, rotation, mute, cleanup, and disabled. Include unsupported routes/providers and external-client race behavior.
- Physical checks use an Android 13–17 phone with built-in earpiece/speaker/mic, including a Samsung SM-S916B (API 37, SM8550) with Google Android System Intelligence `AiAiSpeechRecognitionService` configured; current results are recorded in [testing.md](testing.md#v030-verification-status).
- Keep v0.2.0 physical field coverage for local speech, audio routes, telephony, screen lock/background, and route loss; AOSP emulators cannot cover those.

## Next candidates

- UI/accessibility polish and clearer state messaging for connecting, reconnecting, waiting, permission/form prompts, audio-route changes, and interruption fallback/unsupported states.
- Evaluate an explicit remote interrupt action separate from End call, with clear confirmation and server-process limitations.
- Evaluate richer permission/form support after protocol compatibility and privacy review.

## v0.2.0 baseline (historical scope)

- Native Kotlin, single `:app`, Compose Material 3, Android 13+ (target 37); HTTPS-only OpenCode v2.6.7 connection with encrypted settings and no raw-audio storage.
- Explicit **Start call**, multi-turn calls, Mute, manual **Stop speaking**, routes, End/background cleanup, streaming default-on, durable history settlement, explicit permissions/forms, and no `/interrupt`.
- Historical v0.2.0 verification and measurements remain in [testing.md](testing.md); they are not v0.3.0 acceptance.

## Deferred or excluded for now

- Inbox, `/api/experimental/session/{id}/wait`, full-state re-fetch on reconnect, unbounded history search, custom client options, and `always` permission decisions.
- Form deletion/cancellation, form-state recovery, multi-field or conditional forms, and automatic replies.
- Local turn persistence and unbounded/full history pagination.
- Bundled speech models, separate VAD, cloud speech fallback, telemetry, extra backend services, and Android versions below 13.
- Natural interruption outside built-in earpiece/speaker routes, background monitoring, or model/native dependencies (WebRTC VAD/APM, Silero, ML Kit beta) beyond the evaluation table in [architecture.md](architecture.md).
- Streaming beyond confirmed snapshot/tool-free conditions, raw SSE delta speech, remote configuration changes, `/interrupt`, prompt POST retries or persistent queues, latency guarantees, or any affiliation with Anomaly or OpenCode.

New work should update [protocol.md](protocol.md), [architecture.md](architecture.md), and [testing.md](testing.md), with independent verification before release.
