# Voxsmith v0.4.2

Voxsmith is an independent, experimental Android app for voice conversations with OpenCode. Choose a session, speak a prompt, and hear the reply read aloud. This is not an official OpenCode app and is not affiliated with or endorsed by OpenCode or its maintainers.

**Experimental software, provided without guarantees.** You install, configure, and use Voxsmith at your own risk and responsibility.

## Features

- Connects over HTTPS to OpenCode v2.6.7's experimental API via password or one-time code. Lists sessions with titles and directories. Runs multiple turns after **Start call**.
- **Streaming responses** (default on) may speak eligible tool-free replies early on verified servers. Other turns wait for the saved reply. Later conflicts may silence audio; played audio cannot be recalled.
- Optional (off by default): **Natural interruption** on supported built-in earpiece/speaker routes or, when explicitly selected from **Audio**, a compatible Bluetooth call headset with a supported matching headset microphone; unsupported routes use manual **Stop speaking**. Also optional: **Background conversations** with notification controls.
- **Bluetooth call-headset routing:** with a Bluetooth call headset explicitly selected from **Audio**, replies wait for Android to confirm the route; a playback fallback with that headset still available pauses and retries it once per reply for up to 3 seconds, resuming without replay only on same-device confirmation. Timeouts do not fall back to the phone, and loss, **Stop speaking**/**End**, privacy pause, or failed recovery never trigger automatic playback.
- **Automatic microphone mute** and **Call sound effects** are independent settings. Both are on by default, and changes apply to the next call.

Voxsmith intentionally uses native Android on-device speech recognition and offline TTS instead of another engine. It bundles no models and has no cloud fallback. You can select US English (`en-US`), UK English (`en-GB`), or Greek (`el-GR`). Calls require both on-device speech recognition and an offline text-to-speech (TTS) voice for the selected language.

**Greek (`el-GR`) — current limitation:** Greek was not listed in the available speech language packs on the Samsung Galaxy S23+ and S26 Ultra devices tested. If your device lacks either on-device Greek recognition or an offline Greek voice, use an installed English option for now. Improving Greek support is planned for a future release.

**Call sound effects** controls only taps on Voxsmith's call screen. Voxsmith cannot currently disable recognition tones, such as those heard between Listening and Waiting. Android's public speech recognition API does not expose a switch for them.

## Testing and roadmap

- Voxsmith has primarily been tested on a Samsung Galaxy S23+ running Android 17, mostly with v0.4.1-era builds; compatibility with other devices is not guaranteed. See [v0.4.2 verification status](docs/testing.md#v042-verification-status) for signed-APK, installation, automated, emulator, historical v0.4.1, and field-report checks and limits.
- In limited v0.4.1 testing, disabling automatic mute prevented muting during prolonged silence, and Listening/Waiting tones remained audible with either sound setting; locked-screen silence recovery and the full physical checklist remain unverified.
- **Final signed v0.4.2 field report (Samsung Galaxy S26 Ultra, Android 17):** The user reported playback and Natural interruption working on the final signed APK. This does not establish every audio output, both Bluetooth profiles (SCO/LE), forced fallback, or other edge cases, and no full field acceptance is claimed.
- **Earlier S26 Ultra field report (prior pre-release build, not the final signed APK):** On Android 17, the user reported playback and Natural interruption worked on every output tested, including Bluetooth (select a headset explicitly from **Audio**).
- **Candidates (not promises):** UI/accessibility polish, explicit remote interrupt, and richer permission/form support ([Roadmap](docs/roadmap.md)).

## Build and install

Requires JDK 21 (`JAVA_HOME`), Android SDK Platform 37.0 stable with matching Build-Tools, and `ANDROID_HOME`/`ANDROID_SDK_ROOT` or `local.properties`. Run:

```sh
./gradlew assembleDebug
adb -s "DEVICE_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
```

Replace `DEVICE_SERIAL` with the target serial from `adb devices`; confirm first.

To keep app data, update with the same signing key. Debug keys can differ between machines; for the signed release APK, verify it uses the same release certificate as the installed app, end any active background call, and install in place. If the signature differs, stop rather than uninstalling or clearing data. Never enter secrets via `adb`/logcat or run instrumentation on personal phones ([Testing](docs/testing.md)).

## Setup and first call

Requires Android 13+ (API 33+; target 37) with on-device recognition and offline TTS, and a reachable HTTPS OpenCode v2.6.7 server (experimental API). Plain HTTP, discovery, and redirects are unsupported. Use a system-trusted hostname certificate. Android 17 LAN origins need local-network permission. A TLS proxy must forward SSE (`/api/event`) and `Authorization`, and redact `/auth/connect/<code>` from logs. Background conversations need microphone/notification permissions plus usable controls; calls start only in-app.

1. On the OpenCode host, run:
   ```sh
   opencode pair --url https://opencode.example.com
   ```
   Replace the example with your server's origin. In Voxsmith, enter that origin and only the raw code suffix from the printed link (not the link). Codes expire after 5 minutes and work once. Or use username `opencode` and password, then **Test & save**.
2. Choose language, rate, and features in **Settings** (next call). Press **Start call** on a session; recording starts then.

### Using Voxsmith alongside OpenCode Mobile

If you use both apps on the same phone, notification sounds from the active session may interrupt Voxsmith’s speech and trigger **Resume audio**.

If this happens, **mute notifications for that session in OpenCode Mobile**, not the microphone in Voxsmith. You can leave notifications on for other sessions.

This workaround restored spoken replies on a Samsung Galaxy S26 Ultra running Android 17.

## Controls and limitations

- **Mute / Unmute:** closes microphone and interruption monitor until Unmute without stopping audio. Notification Unmute requires unlock.
- **Stop speaking:** stops local playback and remaining speech. It does not end the call or cancel server work, nor revoke an accepted interruption follow-up.
- **End:** Stops the local call and discards any unsent follow-up. Remote work may continue. Leaving the app or locking the screen ends the call unless **Background conversations** is on.
- **Resume audio:** resumes after transient audio-focus or phone-mode interruption.
- **Automatic microphone mute:** After three consecutive silent recognition results, the default is to mute and wait for **Unmute**. Turn this off to keep retrying during silence. Retries have short listening gaps and can increase battery use and microphone exposure. Manual mute always takes priority.
- **Natural interruption:** off by default. Monitors the microphone during playback on supported built-in earpiece/speaker routes or, when explicitly selected from **Audio**, a compatible Bluetooth call headset. Bluetooth monitoring requires a matching headset microphone; it rejects a phone-mic route. Unsupported routes (such as A2DP-only, wired, and USB) use manual **Stop speaking**. Uses RAM-only audio; one confirmed interruption stops the reply and queues at most one follow-up after settlement. Support and short-word capture vary.
- Speech cleaning is heuristic. Sensitive prose may be read aloud. Permissions allow only `once`/`reject`. Forms accept one simple text field; resolve others in OpenCode. Reconnect never resubmits prompts.
- **Background conversations** cannot guarantee screen-off or lock-screen use or bypass OEM limits; no wake lock is used. When enabled, use the notification to mute, unmute, or end the call.

## Privacy and safety

- No telemetry, ads, or extra backend. Only your OpenCode origin and speech services are contacted.
- Microphone audio uses installed Android speech recognition services. Recognized prompt text is sent to your OpenCode server, which may pass prompt/reply data to model providers. OpenCode keeps server history.
- Settings and credentials use Android Keystore AES-GCM at rest. No raw audio is stored. Active transcript and diagnostics are memory-only. Voxsmith does not log credentials or conversation content.
- Use synthetic data and separate credentials; never share secrets via `adb`/logcat.

## License and documentation

Voxsmith is MIT licensed: [LICENSE](LICENSE). Third-party notices and license texts: [THIRD_PARTY_NOTICES.txt](app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt), [APACHE-2.0.txt](app/src/main/assets/licenses/APACHE-2.0.txt), and [MPL-2.0.txt](app/src/main/assets/licenses/MPL-2.0.txt); the APK also bundles this MIT license as [MIT.txt](app/src/main/assets/licenses/MIT.txt). The Public Suffix List snapshot bundled by OkHttp is under MPL 2.0; its corresponding source is available at no charge at the [commit-pinned snapshot source](https://raw.githubusercontent.com/square/okhttp/be5151ac3b63d3db405b9dbb62632c36cc6a657e/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat).

Details: [Architecture](docs/architecture.md) · [Protocol](docs/protocol.md) · [Testing](docs/testing.md) · [Roadmap](docs/roadmap.md).
