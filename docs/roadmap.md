# Voxsmith Roadmap

Voxsmith v0.2.0 builds on a focused, private workflow: one native Android app, one explicit HTTPS OpenCode v2.6.7 origin, installed on-device/offline platform speech, text prompts, durable final replies, explicit simple permission/form replies, and a configurable confirmed-snapshot **Streaming responses** path.

## v0.2.0 scope

- Native Kotlin, single `:app` module, Compose Material 3, Android 13+ (target 37).
- HTTPS-only connection with password or one-time raw pairing code; Keystore AES-GCM encrypted settings/selection metadata; no automatic discovery. No raw audio stored; the active transcript keeps the latest 100 lines in memory for the current call; server history remains on OpenCode.
- Session list with directory rows and paging; selecting a session opens the call screen; explicit **Start call** begins recording; voice language, speaking rate, and the **Streaming responses** switch are chosen in Settings (the switch applies to the next call). Multiple automatic turns run in one active call with Mute, Stop playback, audio routes, and End call/background cleanup. Empty captures pace at 500 ms then 1 s; three consecutive empty captures auto-mute with an Unmute hint while the call and audio remain active; a 250 ms settling delay follows playback; actionable speech-provider `VoiceFailure` ends the call immediately.
- On-device `SpeechRecognizer` for `en-US`, `en-GB`, `el-GR` with installed-language gating and bounded waits; offline Android TTS with heuristic Markdown/technical/URL/obvious-marker cleaning (heuristic only; model prose can still contain sensitive content and be spoken; stored credentials never pass to speech); no bundled models and no separate VAD.
- Durable turn settlement from OpenCode message history through the durable `idle` message, using the last completed non-error final assistant message excluding `tool-calls`; prompt acknowledgements validate `id`, `sessionID`, and `type == "user"`. SSE delta frames are ignored; terminal/execution/request events act as hints with no per-delta history GETs; reconnect without resubmission; stop playback and call end handled separately.
- **Streaming responses** defaults on for new settings and for upgrades missing the key, honors an explicit off choice, and applies to the next call; ordinary tool-capable turns still settle from durable history. Early speech is limited to confirmed message snapshots for a single unambiguous step on a verified OpenCode v2.6.7 server, with a read-only `GET /api/experimental/session/{id}/context/usage` using `includeText=false` whose session ID matches and whose tool selection is `live` with zero tools. It never reads raw SSE deltas or changes remote configuration. Normal tool-capable sessions still wait for completion, including turns that ultimately use no tool. The transcript is final: if earlier speech conflicts, remaining audio may be suppressed rather than guessing or replaying, but already-played audio cannot be retracted. Mute closes the microphone until Unmute without cancelling audio; Stop speaking stops local playback, suppresses future speech for the turn, and keeps the microphone closed until the remote turn is idle and the drain/250 ms settle complete. Permission requests persist until explicitly answered or resolved in OpenCode; there is no remote cancel (see [protocol.md](protocol.md), [architecture.md](architecture.md), and [testing.md](testing.md)).
- Explicit permissions (`once`/`reject`) and simple single-string forms; unsupported forms directed to OpenCode.

## Next candidates

- **First field milestone:** physical-device validation of English and Greek local speech, wired/earpiece/speaker routes, Bluetooth headset and car mic, incoming calls, screen lock/background, and route loss; if **Streaming responses** is on, also validate eligible early speech, conflicting-audio suppression, and Mute/Stop while remote work is busy. AOSP emulator images lack real speech, telephony, Bluetooth/car audio, and realistic route behavior; cover those on physical devices.
- UI/accessibility polish and clearer state messaging for connecting, reconnecting, waiting, permission/form prompts, and audio-route changes.
- Evaluate an explicit remote interrupt action separate from End call, with clear confirmation and server-process limitations.
- Evaluate richer permission/form support after protocol compatibility and privacy review.

## Deferred or excluded for now

- Inbox, `/api/experimental/session/{id}/wait`, full-state re-fetch on reconnect, unbounded history search, custom client options, and `always` permission decisions.
- Form deletion/cancellation, form-state recovery, multi-field or conditional forms, and automatic replies.
- Local turn persistence and unbounded/full history pagination.
- Bundled speech models, separate VAD, cloud speech fallback, telemetry, extra backend services, and Android versions below 13.
- Streaming beyond the confirmed snapshot/tool-free conditions, reading raw SSE text deltas for speech, changing remote configuration, remote cancellation, or latency guarantees.
- Any affiliation with Anomaly or OpenCode.

New work should update [protocol.md](protocol.md), [architecture.md](architecture.md), and [testing.md](testing.md), with independent verification before release.
