# Crew for iPhone

Watch and answer your agents from your phone. The design is in
[`docs/ios.md`](../docs/ios.md), the protocol in
[`docs/protocol.md`](../docs/protocol.md).

## Getting it

The app is in beta on TestFlight. Every push to this branch that touches
`ios/` builds it and uploads it there
([`.github/workflows/testflight.yml`](../.github/workflows/testflight.yml)).
To be added as a tester, [get in touch](https://github.com/mhudack). Or
build it yourself, below.

```
ios/
  CrewKit/     Swift package: crewd's protocol, and ssh. Builds and tests on Linux too.
    Sources/CrewKit/   CBOR, framing, messages, the cell grid, Connection
    Sources/CrewSSH/   SSHTransport (SwiftNIO SSH), host key pinning, PhoneKey (Secure Enclave)
    Tests/             unit tests, tests against a real crewd, and over ssh
  Crew/        the SwiftUI app
  project.yml  the Xcode project, for XcodeGen
```

## Building the app

On a Mac, with Xcode 16 or later:

```sh
brew install xcodegen
cd ios
xcodegen            # writes Crew.xcodeproj (kept in git, for Xcode Cloud)
open Crew.xcodeproj
```

Then, in Xcode:

1. Select the **Crew** target → **Signing & Capabilities**, and choose your
   team. Change the bundle id from `com.hudack.crew` to one of yours (or set
   `DEVELOPMENT_TEAM`, `bundleIdPrefix` and `PRODUCT_BUNDLE_IDENTIFIER` in
   `project.yml`, and run `xcodegen` again).
2. Pick a simulator or your phone, and Run. Xcode fetches SwiftNIO,
   SwiftNIO SSH and Swift Crypto the first time.

The simulator has no Secure Enclave: the app makes a software key there
instead, kept in the keychain. A phone uses the Secure Enclave.

## Trying it

1. In the app, tap the server icon → **This phone's key** → **Copy the
   command that adds it**, and run that command on the computer (it appends
   the phone's key to `~/.ssh/authorized_keys`).
2. **Add a computer**: a name, and `user@host` (or `user@host:port`). It
   must already have crewd: add it in Crew on your computer first, which
   installs it.
3. The phone must reach the computer on its ssh port: a server with a public
   address, or one on your tailnet with Tailscale on the phone.

The first connection pins the computer's host key, and the app refuses to
connect if it changes later.

## Talking to your agents

Tap the waveform at the top of the agents list (or of an agent) and talk:
"What's everyone doing?", "Tell crew to run the tests", "Approve it", "Go
to auneme". One spoken conversation, with Google's Gemini Live, looks
after every agent on every computer, and tells you when one needs you or
finishes. Before anything that deletes, force-pushes or overwrites, it
reads it back and waits for a yes. It keeps going with the phone locked,
and works with AirPods. The behaviour is shared with the desktop app:
[`share/voice/SPEC.md`](../share/voice/SPEC.md).

It uses your own Gemini API key: make one at
[aistudio.google.com/apikey](https://aistudio.google.com/apikey), then
long-press the waveform → **Voice settings**, tap **Paste** and **Save
key** (tapping the waveform without a key opens it too). The key stays in
the phone's keychain. The bar at the bottom shows what it's doing, and
has mute, the transcript and stop.

In a debug build, the launch argument `-CrewVoiceWAV name.wav` streams a
recording (bundled, in the app's Documents, or a full path) in place of
the microphone.

## Tests

CrewKit's tests run anywhere Swift does. On Linux, in a container, with
sshd and crewd set up for the ssh tests:

```sh
bin/test-ios
```

On a Mac:

```sh
cd ios/CrewKit
CREWD=$PWD/../../dist/crewd-darwin-$(uname -m | sed s/arm64/aarch64/) swift test
```

(`bin/build-crewd` makes `dist/`. Without `CREWD` the crewd tests are
skipped; without `CREW_SSH_TEST` the ssh tests are.)

## What's been checked, and what hasn't

- **CrewKit and CrewSSH** build without warnings, and their 22 tests pass
  on Linux. Those tests cover a real crewd (create, attach, type, resize,
  rename, close, reconnecting, attention) and a real sshd (the exact
  command the window runs, host key pinning, a refused key, a missing
  crewd).
- **The app** builds in CI with Xcode and runs on a phone from TestFlight.
  It has no UI tests yet; what it does on screen is checked by hand.
- **The voice supervisor's** protocol, tools, name matching, destructive
  check and announcements are CrewKit tests (with `share/voice/cases.json`
  and a fake Gemini server). The microphone, AirPods and the locked phone
  are checked by hand.
