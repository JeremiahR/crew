# Crew for iPhone

Watch and answer your agents from your phone. The design is in
[`docs/ios.md`](../docs/ios.md), the protocol in
[`docs/protocol.md`](../docs/protocol.md).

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
   team. Change the bundle id from `com.example.crew` to one of yours (or
   set both in `project.yml`, and run `xcodegen` again).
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
- **The app's model** (`Crew/Model`) type-checks against CrewKit on Linux,
  with a stand-in for the key.
- **The SwiftUI views** and **PhoneKey** (Secure Enclave, keychain) have
  only been parsed, not compiled: they need Apple's SDKs. Expect a few small
  fixes the first time Xcode builds them.
- No app icon yet: `Crew/Assets.xcassets/AppIcon.appiconset` is empty.
