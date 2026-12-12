# Crew for iPhone

A design for the first iPhone app: watch your agents and answer them from
your phone. It speaks the protocol in [`protocol.md`](protocol.md), over
ssh, to the same `crewd` the window talks to. Nothing on the server changes
for v0.

## What it's for

You leave your desk, and five agents keep working. From your phone you want
to:

1. See which agents are working, which are waiting for you, and which
   stopped.
2. Open one and read what it's doing, scrolled back as far as you like.
3. Answer it: approve a step (`1`, `y`), type a sentence, stop it (Esc,
   Ctrl-C).
4. Now and then, start a new agent in a folder.

It's not for a long typing session at a terminal. Answers are short, and the
app is built around that.

**Not in v0:** push notifications (they need the hub; see
[Later](#later-the-hub)), sync between devices, sharing with other people,
iPad layouts, a general ssh terminal.

## How it connects

Like the window does to another computer: ssh, then `crewd --stdio`.

- **ssh in the app.** [SwiftNIO SSH](https://github.com/apple/swift-nio-ssh)
  (Apple, Apache 2.0). The app opens one connection per computer, and one
  exec channel on it running the same command as the window:
  `sh -lc 'PATH="$HOME/.local/bin:$PATH" exec crewd --stdio'`.
- **Keys.** The app makes a P-256 key in the Secure Enclave the first time it
  runs. It never leaves the phone. (Requiring Face ID to use it is possible,
  but every reconnect would ask; v0 doesn't.) ssh
  knows it as `ecdsa-sha2-nistp256`, which every OpenSSH accepts. Adding a
  computer shows the public key with a Copy button and the one line to run
  on it:

  ```
  echo 'ecdsa-sha2-nistp256 AAAA… crew-iphone' >> ~/.ssh/authorized_keys
  ```

  No passwords, and no private keys pasted into the phone.
- **Host keys.** Trust on first use: show the fingerprint when adding a
  computer, pin it, and refuse to connect if it changes.
- **Reaching the computer.** v0 needs a computer the phone can reach on
  port 22: a server with a public address (like the Hetzner box), or one on
  your tailnet with Tailscale running on the phone. Not having to do that is
  what the hub's relay is for.
- **crewd not installed.** The window installs crewd when it adds a
  computer. The phone doesn't, in v0: it says to add the computer in the
  window first. (Installing from the phone is possible later: it would carry
  the same bundle.)

## Screens

### Agents

The home screen: every agent on every computer, grouped by computer, in the
order the window has them (crewd's order, so they match).

```
 Hetzner                                    ●
 ┌──────────────────────────────────────────┐
 │ ● api            Fix the flaky login test │  busy (pulsing accent)
 │ ◉ website        Waiting for approval     │  attention (solid accent)
 │ ○ docs           ~/src/docs               │  stopped
 └──────────────────────────────────────────┘
 Mac                                        ●
 │ ● crew           Writing the iOS design   │
```

- Each row: status dot, `name`, then `title` (or the folder when there's no
  title), and the agent's icon. The dot means what it means in the window.
- Agents with `attention` sort into a **Waiting for you** section at the top.
  That's the reason to open the app.
- Swipe actions: Restart, Close (asks first). Long-press: Rename.
- Pull to refresh reconnects.
- A computer it can't reach shows why ("Can't connect to Hetzner: …") and
  Try again, as the window's sidebar does.
- `+` opens New agent.

### Agent

The terminal, and the keyboard going straight into it.

```
┌────────────────────────────────────┐
│ ‹ Agents   api · Hetzner      ⋯    │
├────────────────────────────────────┤
│                                    │
│  terminal: scrollback above,       │
│  screen at the bottom              │
│                                    │
├────────────────────────────────────┤
│ ⌨ Type                 🎤 Message  │  until you type
└────────────────────────────────────┘

While typing, above the keyboard:
│ esc ctrl tab ⇧tab ← ↑ ↓ →   🎤  ⌄ │
```

- **The terminal** is a native view of crewd's cell grid; see
  [Rendering](#rendering). It follows the bottom as output arrives, unless
  you scroll up; a "Jump to bottom" button appears then.
- **Typing goes to the terminal**, key by key, as in the window: tap the
  terminal (or Type) to bring up the keyboard. A strip above it has the keys
  the iPhone keyboard lacks: Esc, Ctrl (held for the next key), Tab,
  Shift-Tab and the arrows, which repeat when held. Its `⌄` puts the
  keyboard away; so does dragging the terminal down into it.
- **Message** (🎤, below the terminal and on the strip) opens a sheet to
  write, or dictate, a whole message, sent as a `paste` then Enter. It keeps
  what you didn't send. iOS doesn't let an app start dictation itself, so
  it's the keyboard's microphone in that sheet.
- `⋯` also has Restart, Rename, Close, and the folder.
- Opening an agent sends `view` (clearing its attention); leaving sends
  `unview`.

### New agent

A sheet: computer, agent (Claude Code, Codex, Antigravity), folder, and
"Skip permission prompts". The folder field offers `recent` folders, and
completes as you type with `complete`. Errors in `create`'s reply show under
the field, worded as the window words them.

### Computers

In Settings: the computers, each `user@host` and port, its key's
fingerprint, and Remove. Add computer asks for the address, connects, shows
the host key to accept, and shows the phone's public key to put on it if
the login is refused.

## The terminal size

crewd's terminals have one size, and the last client to `attach` or
`resize` sets it (see the protocol). A phone in portrait fits about 45
columns, the window over 100.

**v0: the phone takes the terminal while you use it.** Opening an agent
attaches at the phone's size: columns from the view's width and the font's
cell width, rows from its height (above the keyboard, while typing). The agents reflow to
it (Claude Code and Codex redraw at the new size, and libvterm reflows the
scrollback). When you're back at the desk, typing in the window takes the
size back, as it already does with two windows. That's the model there is,
and it suits the case: when you're on your phone, you aren't at the window.

Rotating, or the keyboard opening and closing, sends `resize`. The size
only changes when you stop rotating or resizing: no storm of resizes.

**Later: peek.** To look without disturbing the size, attach without one
(the protocol change it needs is noted in `protocol.md`), and draw the
terminal at its own width, zoomed out, with pinch to zoom and sideways
scrolling. Useful while someone is at the window; not needed for v0.

## Rendering

No terminal emulator in the app: crewd sends cells.

- **Model** (in CrewKit): a `Screen` of rows of `Cell` (character, attrs, fg,
  bg, width), a scrollback ring of up to 10,000 lines, the cursor, alt, mouse
  mode. It applies `snapshot` and `update` exactly as `src/session.cpp` does,
  and checks `sb` to know when to reattach.
- **View:** a UIKit scroll view as tall as all the lines, with one small
  view per line in view, placed where its line is and drawn with Core Text,
  every glyph on its cell. Scrolling moves them, recycling the ones that
  leave; a line that changes redraws just its own view, whole. (A first
  version made each line a SwiftUI `Text`, rebuilt on every update, and
  typing lagged badly; a second drew one canvas over the view with partial
  redraws, and iOS doesn't keep a view's old pixels for that reliably, so
  lines got drawn over.)
- **Font:** SF Mono (Menlo before it), at a size you set; 13 pt gives about
  45 columns on a 6.1" phone.
- **Colors:** the theme's 16 colors and default fg/bg, the xterm palette for
  16–255, and RGB as is. Two themes to start: Cosmos Latte (light) and a
  dark one, following the system's appearance.
- **Attributes:** bold, italic, underline styles, strike, reverse, conceal,
  dim through color. Wide characters and emoji take two cells. Blink is
  drawn steady.
- **Selection** (not yet): long-press a line to select and copy text.

## Staying connected

iOS freezes an app soon after it leaves the screen, and its connections
die. So the app doesn't try to stay connected:

- **Going to the background:** nothing to do; the agents run in crewd either
  way.
- **Coming back:** reconnect every computer, `hello`, and `attach` the agent
  on screen. Its `snapshot` brings it up to date. On a good connection that
  takes well under a second; the last screen stays visible meanwhile,
  dimmed, with "Reconnecting…".
- **Network changes** (Wi-Fi to cellular): ssh drops; reconnect with
  backoff, while the app is on screen.
- **Keepalive:** ssh keepalives every 15 s, as the window sends.

Without the hub there's no way to tell you an agent is waiting while the app
is closed. Background refresh runs too seldom and too unpredictably to
fake it, so v0 doesn't try.

## Code

In this repo, under `ios/` (see `ios/README.md` to build it):

```
ios/
  CrewKit/          Swift package; builds and tests on Linux too
    Sources/CrewKit/
      CBOR.swift        encode/decode CBOR
      Frame.swift       length-prefixed frames over a byte stream
      Messages.swift    Agent (meta), Welcome, keys and modifiers
      Cells.swift       cells, colors, attributes; decoding a Row
      Screen.swift      the cell grid: apply snapshot and update
      Connection.swift  hello/welcome, requests with r, attach, input
      Transport.swift   protocol: a byte stream to crewd; a local process
    Sources/CrewSSH/
      SSHTransport.swift  ssh with SwiftNIO SSH; host key pinning
      PhoneKey.swift      the Secure Enclave key, in the keychain
    Tests/CrewKitTests/   unit tests; against a real crewd; over a real sshd
  Crew/             the iOS app: SwiftUI
  project.yml       XcodeGen, so no .xcodeproj in git
```

- **The protocol knows nothing of ssh.** A `Transport` is a byte stream. The
  app's is ssh (CrewSSH); tests also run `crewd --stdio` as a local process.
  The hub's relay will be a third.
- **Its own CBOR**, as crewd has: the subset crewd sends is small, and a
  dependency would be bigger than the code.
- **CrewKit builds and tests on Linux** (`bin/test-ios`, in a container),
  against the crewd built here, and over ssh to a real sshd. Everything but drawing and ssh can be written and tested
  off the Mac. The app itself needs Xcode on a Mac.
- **Deployment:** iOS 17. TestFlight to begin with, which needs an Apple
  Developer account.

## Milestones

1. **CrewKit**, tested against a real crewd on Linux: connect, list, attach,
   a correct screen through snapshot and update, input.
2. **Read-only app**: add a computer, keys, the agents list, the terminal
   view. On TestFlight.
3. **Answering**: typing into the terminal, the key strip, messages, view/unview and attention, the
   Waiting for you section.
4. **The rest of v0**: new agent, rename, restart, close,
   themes.

## Later: the hub

The hub (the paid part) gives the phone what ssh can't:

- **A relay**, so the phone reaches a computer that isn't on the internet,
  without Tailscale. crewd connects out to the hub; the phone connects to
  the hub; the bytes are end-to-end encrypted between phone and crewd. In
  CrewKit, it's another `Transport`.
- **Push:** crewd tells the hub when an agent wants attention, and the hub
  sends a notification: "website is waiting for you". Then a Live Activity
  for a busy agent.
- **Sign-in** instead of keys pasted into `authorized_keys`, and the same
  list of computers on every device.

## Open questions

- **Name and icon** in the App Store: "Crew" is likely taken.
- **Apple Developer account**: personal or a company's? It's whose name the
  app ships under.
- **Approving from a notification** ("1 / 2 / 3" buttons on the push)
  would be the best feature of the hub version. It needs crewd to know when
  an agent is asking a question, which today it doesn't: only that it went
  quiet.
