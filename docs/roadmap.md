# Voxsmith Roadmap

Voxsmith v0.1.0 targets a focused, private workflow: one native Android app, one explicit HTTPS OpenCode v2.6.7 origin, installed on-device/offline platform speech, text prompts, durable final replies, and explicit simple permission/form replies.

## v0.1.0 scope

- Native Kotlin, single `:app` module, Compose Material 3, Android 13+ (target 37).
- HTTPS-only connection with password or one-time raw pairing code; Keystore AES-GCM encrypted settings/selection metadata; no automatic discovery. No raw audio stored; the active transcript keeps the latest 100 lines in memory for the current call; server history remains on OpenCode.
- Session list with directory rows and paging; selecting a session opens the call screen; explicit **Start call** begins recording; voice language and speaking rate are chosen in Settings. Multiple automatic turns run in one active call with Mute, Stop playback, audio routes, and End call/background cleanup. Empty captures pace at 500 ms then 1 s; three consecutive empty captures auto-mute with an Unmute hint while the call and audio remain active; a 250 ms settling delay follows playback; actionable speech-provider `VoiceFailure` ends the call immediately.
- On-device `SpeechRecognizer` for `en-US`, `en-GB`, `el-GR` with installed-language gating and bounded waits; offline Android TTS with heuristic Markdown/technical/URL/obvious-marker cleaning (heuristic only; model prose can still contain sensitive content and be spoken; stored credentials never pass to speech); no bundled models and no separate VAD.
- Durable turn settlement from OpenCode message history through the durable `idle` message, using the last completed non-error final assistant message excluding `tool-calls`; prompt acknowledgements validate `id`, `sessionID`, and `type == "user"`. SSE delta frames are ignored; terminal/execution/request events act as hints with no per-delta history GETs; reconnect without resubmission; stop playback and call end handled separately.
- Explicit permissions (`once`/`reject`) and simple single-string forms; unsupported forms directed to OpenCode.

## Next candidates

- **First field milestone:** physical-device validation of English and Greek local speech, wired/earpiece/speaker routes, Bluetooth headset and car mic, incoming calls, screen lock/background, and route loss. AOSP emulator images lack real speech, telephony, Bluetooth/car audio, and realistic route behavior; cover those on physical devices.
- UI/accessibility polish and clearer state messaging for connecting, reconnecting, waiting, permission/form prompts, and audio-route changes.
- Evaluate an explicit remote interrupt action separate from End call, with clear confirmation and server-process limitations.
- Evaluate richer permission/form support after protocol compatibility and privacy review.

## Deferred or excluded for now

- Inbox, `/api/experimental/session/{id}/wait`, full-state re-fetch on reconnect, unbounded history search, custom client options, and `always` permission decisions.
- Form deletion/cancellation, form-state recovery, multi-field or conditional forms, and automatic replies.
- Local turn persistence and unbounded/full history pagination.
- Bundled speech models, separate VAD, cloud speech fallback, telemetry, extra backend services, and Android versions below 13.
- Any affiliation with Anomaly or OpenCode.

New work should update [protocol.md](protocol.md), [architecture.md](architecture.md), and [testing.md](testing.md), with independent verification before release.
