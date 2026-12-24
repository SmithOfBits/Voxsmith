# OpenCode V2 Protocol Contract (target v2.6.7)

Voxsmith targets OpenCode **v2.6.7**, using its experimental HTTP API. Verified in a disposable v2.6.7 instance: public schema; test password and pairing-token auth, pairing-code reuse rejection; prompt idempotency; session, form, and permission endpoints; ordering and events. The lab observed `session.execution.succeeded` over SSE and the idle marker as a durable message; settlement uses that durable `idle` message and does not require a `session.idle` SSE frame. Sources: [OpenCode docs](https://opencode.ai/docs/), [Web/pairing](https://opencode.ai/docs/cli/web/), [API](https://opencode.ai/docs/build/api/), [OpenAPI](https://opencode.ai/docs/openapi.json), [v2.6.7 source](https://github.com/anomalyco/opencode/tree/v2.6.7), and [opencode-mobile Android](https://github.com/anomalyco/opencode-mobile/tree/dev/android).

## Origin and authentication

- Accept an explicit `https://` origin only; disable redirects and automatic discovery. Treat 3xx responses as errors.
- Basic auth uses UTF-8 `username:password`, Base64 encoded. The username defaults to `opencode`; pairing always uses `opencode`. The secret is the configured server password or the token returned by pairing. Credentials stay out of URLs and logs.
- **Pairing code entry:** require an HTTPS origin plus the raw one-time code. Send **once** `GET /auth/connect/{code}` with `Accept: application/json`, no Authorization header, and no redirects. On 200, `{"token":"..."}` becomes the Basic password for username `opencode`. Codes expire in 5 minutes and are single-use; 401/403 means invalid, used, or forbidden. Never retry automatically after a transport failure (the code may be spent) and never open or embed it in a browser preview.
- **Other origins:** `GET /api/info` with auth checks identity and version, returning `version` (expect v2.6.7) without redirects. Android 17 LAN origins need runtime `ACCESS_LOCAL_NETWORK`; the UI may offer an optional LAN permission button and reports denial.

## Used endpoints

All calls use `Accept: application/json` except SSE, and carry Basic auth after pairing.

| Purpose | Request | Voxsmith use |
| --- | --- | --- |
| Server info | `GET /api/info` | Verify identity, version, and readiness. |
| Session list | `GET /api/session?limit=50&parentID=null&archived=false&order=desc`, then `cursor=<next>&limit=50` | Rows include `location.directory` and title for project selection. Directory appears in each row; listing needs no directory filter. |
| Session check | `GET /api/session/{id}` | Confirm session exists and detect busy state (`time.busy`/`time.idle`). |
| Send prompt | `POST /api/session/{id}/prompt` with `{"id":"msg_...","text":"..."}` | Text only; 2xx queues the prompt. Validate acknowledgement `id == promptId`, `sessionID == sessionId`, `type == "user"`. Completion comes from settled history. Default delivery/resume. |
| Event stream | `GET /api/event` with `Accept: text/event-stream` | Volatile wakeup hints only; reconnect without resubmitting. |
| Message history | `GET /api/session/{id}/message?order=desc&limit=40`, then cursor pages | Authoritative completion settlement via bounded backward lookup. |
| Pending permissions | `GET /api/session/{id}/permission` | Explicit `once`/`reject` reply only. |
| Permission reply | `POST /api/session/{id}/permission/{requestID}/reply` with `{"decision":"once"\|"reject"}` | Only after explicit user choice. |
| Pending forms | `GET /api/session/{id}/form` | Only a single simple visible string field is answerable. |
| Form reply | `POST /api/session/{id}/form/{formID}/reply` with `{"answer":{fieldKey:answer}}` | Only after explicit user submission; unsupported forms are directed to OpenCode. |

## Prompt turn and authoritative settlement

1. **Send once per turn:** generate a unique client ID `msg_<UUID>` in memory and POST `{id, text}`; the same call can run multiple automatic turns, each with a fresh ID. Turn intent is never persisted. A non-blank trimmed transcript is required; blank results are discarded locally. A 2xx response must return a user acknowledgement whose `id`, `sessionID`, and `type` match the prompt; otherwise treat the send as uncertain. The server deduplicates the same prompt ID; the client never resubmits on reconnect and reports an ambiguous failure without auto-retry.
2. **Wake and reconcile:** SSE is live-only, volatile, and lossy (client docs note no replay or automatic reconnection). Voxsmith ignores `session.text.delta` frames. Terminal/execution and permission/form events (`session.execution.*`, permission/form events) act as wakeup hints; a polling loop reads durable message history and pending permission/form lists. On stream loss, show `Reconnecting`, retry a bounded number of times, and keep reconciling without resubmitting the prompt.
3. **Settle from history:** search message history (bounded backward pages of 40) for the user message with `id == msg_...`. In chronological order after it, select the last non-blank completed non-error assistant message (`content` parts `type:"text"`), excluding finish values `tool-calls`, `error`, and `content-filter`; ignore reasoning, tools, and other types. Stop at the first durable `type:"idle"` message:
   - `outcome:"succeeded"` with non-blank final text -> final text (or error when no text);
   - `failed` -> failure;
   - `interrupted` -> interrupted;
   - another user message during the active turn -> explicit failure ("another message arrived").
   If the prompt cannot be confirmed within the bounded lookup, fail with "prompt could not be confirmed"; avoid claiming completion or scanning indefinitely.
4. **Ignore deltas and avoid replay:** `session.text.delta` (`{sessionID, assistantMessageID, ordinal, delta}`) frames are ignored entirely. The durable `idle` message is authoritative. Final text passes through `speech.prepareSpeech`, which heuristically omits Markdown, technical noise, URLs, and obvious marker patterns. Model prose can still contain sensitive content and be spoken; Voxsmith never passes stored credentials to speech. Already-settled history is never replayed on reconnect.
5. **Stop playback vs call end:** stopping playback cancels the current TTS utterance locally and leaves the call active, with call audio ownership held and listening/waiting able to continue. Ending the call or foreground `onStop` cancels capture, TTS, turn collection, and late updates; it releases call audio and never calls `/interrupt`, cancels server work, or persists state. Late server completion is discarded after call end. Reconnect only reconciles the active local call and never sends a new prompt.

## Permissions and forms (explicit only)

- **Permissions:** list pending requests for the session; show action, resources, and message explicitly. Reply only with `once` or `reject` after an explicit user action. Decisions are limited to those two options; automatic decisions are disabled. Events may wake the loop; the pending list is the reconciled input.
- **Forms:** answer only a form with exactly one visible field where `type == "string"` and a non-blank field key exists, and the field has no `when` conditions. Render title/detail/options; support choosing an option or entering custom text as allowed. Reply only after explicit submission. All other form shapes are unsupported: show "Complete this request in another OpenCode client" and resolve them in OpenCode. Form cancellation, deletion, and form-state recovery are outside v0.1.0.

## Not used in v0.1.0

The server also exposes inbox, `POST /api/experimental/session/{id}/wait`, `POST /api/session/{id}/interrupt`, `always` permission decisions, and form state/cancellation (`GET`/`DELETE` form). Voxsmith's v0.1.0 flow does not call or depend on inbox, wait, full-state re-fetch on reconnect, unbounded/full history pagination, or custom client options.

## Limitations

- Experimental selected-instance API; pin and verify v2.6.7 compatibility and expect possible change.
- Bounded history lookup can fail to confirm a prompt when it falls outside fetched pages; SSE can be lost or delayed while polling continues.
- Permissions support `once`/`reject`; forms support a single simple string field. Other requests must be resolved in OpenCode and block the turn until then.
- Call end leaves OpenCode running; `/interrupt` is outside v0.1.0. Late messages are discarded after call end. Voxsmith stores no raw audio, keeps the transcript in memory only for the active call, encrypts settings and selection metadata, and leaves session history on the OpenCode server.
- Voice depends on device-installed on-device recognizer languages and offline TTS voices; availability, latency, and Greek quality vary by device/OEM. HTTPS and Android 17 LAN permission remain deployment requirements.
