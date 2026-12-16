# Crew for Android

Watch and answer your agents from your Android phone. Speaks the same crewd
protocol ([`docs/protocol.md`](../docs/protocol.md)) and voice supervisor spec
([`share/voice/SPEC.md`](../share/voice/SPEC.md)) as the desktop and iPhone apps.

```
android/
  crew-kit/     Pure Kotlin/JVM library: crewd protocol, SSH transport, Sync, Config,
                Markdown parser, and Supervisor/voice session.
    src/main/kotlin/com/hudack/crew/kit/
      CBOR.kt, Frame.kt, Messages.kt, Cells.kt, Screen.kt, Transport.kt, Connection.kt,
      Config.kt, SyncClient.kt, Markdown.kt
      ssh/      SSHEndpoint, SSHKeys (ECDSA P-256), HostKeyPin, SSHTransport (JSch + BouncyCastle)
      voice/    GeminiLive, NameMatcher, Destructive, VoiceTools, SupervisorStream, VoiceSession
    src/test/   Unit tests, MarkdownTests, SyncTests, StreamTests, VoiceTests (share/voice/cases.json),
                real crewd, and real sshd tests
  app/          Jetpack Compose Android app (minSdk 26, targetSdk 35)
    model/      Android Keystore P-256 PhoneKey, Computers, HostModel, AppModel,
                ConfigModel, SyncStore, SyncModel, StreamModel
    ui/         AgentsScreen, AgentScreen, TerminalView, KeyStrip, MessageSheet,
                ComputersScreen, NewAgentSheet, MarkdownView, VoiceViews
    voice/      Android Keystore-encrypted GeminiKey, OkHttp GeminiSocket & GeminiTextClient,
                echo-cancelled VoiceAudio, foreground VoiceService, VoiceModel
```

## Shared with desktop and iPhone

- `share/voice/prompt.md` and `share/voice/SPEC.md` are bundled directly as
  Android assets via Gradle (`assets.srcDirs`), not copied.
- `share/voice/cases.json` is read directly by `VoiceTests`.
- `crewd/protocol.h` constants (`protocolVersion`, `frameLimit`) are checked by
  `CodingTests`.
- The adaptive launcher icon is derived directly from `share/crew.svg`.

## Building the APK locally

Requires **JDK 21** (or 17) and the **Android SDK** (platform 35 & build-tools).

```sh
bin/build-android
```

That builds the debug APK at `android/app/build/outputs/apk/debug/app-debug.apk`
and copies it to `dist/crew-android.apk`. Install it on a phone over USB with:

```sh
adb install -r dist/crew-android.apk
```

(`bin/build-android --release` builds an unsigned release APK.)

## Trying it

1. In the app, tap the server icon → **This phone's key** → **Copy command**,
   and run it on each computer (it appends the phone's Android Keystore P-256
   public key to `~/.ssh/authorized_keys`).
2. **Add a computer**: a name and `user@host` (or `user@host:port`). The
   computer must already have `crewd` installed (adding it in Crew on your
   desktop installs it automatically).
3. The phone must reach the computer on its SSH port (public address or
   Tailscale).

The first connection pins the computer's host key (TOFU); if it changes later,
Crew refuses to connect.

## Talking to your agents

Tap the waveform icon in the top bar (or long-press for **Transcript** /
**Voice settings**) and talk: *"What's everyone doing?"*, *"Tell crew to run the
tests"*, *"Approve it"*.

Paste your own Gemini API key from
[aistudio.google.com/apikey](https://aistudio.google.com/apikey) in **Voice
settings** — it is encrypted in Android Keystore and sent only to Google in the
`x-goog-api-key` header. A foreground microphone service keeps the conversation
going with the screen locked and earbuds connected.

## Tests

```sh
bin/test-android
```

Runs `crew-kit`'s JVM test suite against a real locally built `crewd`, a
temporary local `sshd` (when `sshd` is installed), and every test case in
`share/voice/cases.json`.
