# Crew

**Your agents, everywhere.**

Run Claude Code, Antigravity, and Codex side by side on your computer or on a
remote machine over SSH. Close Crew and your agents keep working. Open it
again and pick up right where you left off.

Run your agents on an always-on server and they’ll keep working even when
you close your laptop. Watch and answer them from your iPhone, too, or just
talk to them.

![Crew in the Cosmos Latte theme, with a Claude Code agent at work and three more](screenshot.png)

_Coming soon_: shared state across computers and phones so you can check in
and answer your agents from your iPhone.

**iPhone app (beta).** It's on TestFlight: to be added as a tester,
[get in touch](https://github.com/mhudack). Or build it yourself from
[`ios/`](ios), whose [README](ios/README.md) has the steps.

- **Every agent in the sidebar**: its name, its folder or the title the agent
  sets, and a dot for what it's doing. Amber, with a ring spreading from it,
  means it's waiting for you (a permission, a question, signing in): the row
  says what for and gives a little shake when it starts waiting. Green,
  breathing slowly, means it's at work; a solid accent dot means it finished
  while you were looking at another one; a small gray dot means it has nothing
  to do; red means something went wrong; a hollow ring means it isn't running
  or its computer can't be reached. F1 shows the legend.
- **Real terminals.** Each agent runs on its own pseudo-terminal, drawn by
  libvterm, with color, scrollback, mouse selection, and bracketed paste.
  Agents keep running while another one is shown.
- **Agents outlive the window.** The terminals belong to `crewd`, a small
  background service the window starts when it isn't already running. Quit
  Crew, or rebuild and restart it, and every agent keeps working; the next
  window finds each one as it was, screen and scrollback included.
- **Agents on other computers.** Add a computer in the New agent dialog
  (an alias from `~/.ssh/config`, or `user@host`) and start agents there.
  When `crewd` isn't there yet, the window installs it there by itself, in
  `~/.local/bin`, without root. It reaches that computer's `crewd` over ssh and lists its agents
  under its name. When the connection drops, the agents carry on, and the
  window reconnects by itself and catches up.
- **Picks up where it left off.** When `crewd` itself stops (a reboot,
  `crewd --stop`), it still remembers its agents. A Claude Code
  agent gets its own conversation id when it is created and resumes that
  conversation the next time `crewd` starts it, even when several share a
  folder. Codex picks its own id once something has been said; Crew finds
  it in Codex's session files and resumes it with `codex resume` from then
  on. Restored agents start the first time you show them.
- **Skip permissions, per agent.** Turn on Skip permissions in the New
  agent dialog (or press `Ctrl+D` there) and the agent starts with
  `--dangerously-skip-permissions` (Codex:
  `--dangerously-bypass-approvals-and-sandbox`): it runs commands and
  changes files without asking. It stays that way when the agent restarts, and the
  sidebar and the top bar say “auto” beside it.
- Agents run in your login shell, so they find the same `PATH` a terminal
  would (mise, Omarchy's agent accounts, and so on).

## Install

```sh
bin/build
cmake --install build --prefix ~/.local
```

Crew is then in the app launcher, with `crewd` beside it in
`~/.local/bin`. It needs Qt 6; libvterm comes with it (`3rdparty/libvterm`).

`bin/build` also runs `bin/build-crewd`, which cross-compiles `crewd` for
other computers into `dist/`: static Linux binaries for x86_64 and aarch64,
and macOS ones for both, with zig in a podman container. The window carries
them. Without podman it carries only `crewd`'s source.

### On macOS

```sh
brew install qt
CMAKE_PREFIX_PATH="$(brew --prefix qt)" bin/build
cmake --install build --prefix ~/Applications
```

That puts `Crew.app` in `~/Applications`, with `crewd` inside it. It uses
Homebrew's Qt; for a Mac without it, `bin/package-macos` copies Qt into the
app and zips it as `build/Crew-macos.zip`. Each CI run on GitHub leaves one
of those to download, too. That one isn't signed by a developer, so the first
time, right-click Crew.app and choose Open (or run
`xattr -dr com.apple.quarantine Crew.app`).

Installing signs the app (`bin/sign-macos`), so that macOS remembers it may
use the microphone when you build it again. That takes an Apple Development
certificate, which Xcode makes: set `CREW_SIGN_TEAM` to your team's id.
Without one, macOS asks again after each build.

On a Mac, Cmd is Crew's and Ctrl is the agent's: the shortcuts on the F1
sheet use Cmd, Cmd+C and Cmd+V copy and paste, and Ctrl+C reaches the
agent. Option types the characters macOS gives it.

### On another computer

A computer that runs agents for windows elsewhere only needs `crewd`. It's
plain C++ with libvterm and nothing else: no Qt, no packages.

The window installs it there by itself when you add the computer and it
isn't there yet, and offers to (Install crewd) when it goes missing later.
Over ssh, it copies the `crewd` built for that system to `~/.local/bin`, or
builds it there from source when it carries none for that system, which
takes only a C and C++ compiler. When a computer runs another version of
`crewd`, the window offers to update it (Update crewd), which stops the
agents running there.

The window runs `ssh <computer> crewd --stdio` in a login shell, with
`~/.local/bin` on the `PATH`, so ssh has to log in without asking for a
password (a key, or the ssh agent). Install the agents there too, signed in.
The window and `crewd` check they speak the same version of their protocol,
and the window says so when they don't.

To install it by hand instead, `cmake -S . -B build -DCREW_DAEMON_ONLY=ON`
builds `crewd` alone, with nothing but a compiler and CMake, and
`cmake --install build --prefix ~/.local` puts it in place.

### crewd

```sh
crewd --stop     # stop every agent, and crewd with them (to update crewd, say)
crewd            # run it in the foreground, to watch what it does
```

`crewd` listens on `$XDG_RUNTIME_DIR/crew/crewd.sock`, keeps its agents in
`~/.config/crew/sessions.json`, logs to `~/.config/crew/crewd.log` when the
window started it, and quits by itself a minute after the last agent stops
with no window open. The window keeps its own settings, and the computers
you've added, in `~/.config/crew/window.json`. A rebuilt `crewd` takes over
once the running one stops: `crewd --stop` stops the agents too, and Claude
Code and Codex pick up their conversations when they start again.

## Keyboard

Every key not listed here goes to the agent.

| Key | Does |
| --- | --- |
| `Ctrl+Shift+K` (`⌘K` on macOS) | Find an agent and go to it, or do anything: restart, rename, close or move any agent, start one in its folder, and the rest of this list. Words match in any order ("close api"); Tab on an agent lists what can be done to it |
| `Ctrl+Shift+N` | New agent (Shift+Tab in the dialog picks Claude Code, Antigravity or Codex; Tab completes the folder, then moves to the name) |
| `Ctrl+PgUp` / `Ctrl+PgDn` | Previous or next agent |
| `Ctrl+1` … `Ctrl+9` | Go to an agent |
| `Ctrl+Shift+PgUp` / `PgDn` | Move an agent up or down (or drag it in the sidebar) |
| `Ctrl+Shift+F` | Find an agent |
| `F2` | Rename an agent (or double-click it) |
| `Ctrl+Shift+R` | Restart the agent |
| `Ctrl+Shift+W` | Close the agent |
| `Enter` | Start a stopped agent again |
| `Ctrl+Shift+C` / `Ctrl+Shift+V` | Copy or paste |
| `Shift+PgUp` / `Shift+PgDn` | Scroll back |
| `Ctrl+=` / `Ctrl+-` / `Ctrl+0` | Larger, smaller, or default text |
| `Ctrl+\` | Show or hide the sidebar |
| `Ctrl+Shift+S` | Open the Supervisor, with the keyboard in its message box |
| `Ctrl+Shift+Space` | Supervisor voice on or off |
| `Ctrl+,` | Settings (`⌘,` on macOS) |
| `F1` | Every shortcut |
| `Ctrl+Q` | Quit (the agents keep running) |

Selecting with the mouse copies to the primary selection, and the middle
button pastes it. Hold Shift to select when the agent has the mouse.

## Supervisor

One conversation about every agent at once, on every computer, typed or
spoken. Ask what everyone's doing, tell one what to do, answer the one that's
waiting ("approve it", "the second one"), show one, or close one. Press
Supervisor in the top bar, or `Ctrl+Shift+S` (`Cmd+Shift+S` on a Mac), and a
panel opens beside the terminal: what you said, what the Supervisor said, and
a line for each thing it did.

Click the amber waiting count to filter the sidebar. When Crew recognizes
the current prompt, the Supervisor can submit one of the offered choices.
On iPhone, tap Review in the agent's terminal. If the prompt changed, is
unfamiliar, or comes from an older daemon, answer in the terminal instead.
See [the session observer](docs/observer.md) for supported prompts and replay tests.

Type at the bottom of the panel, and Enter sends (Shift+Enter starts a new
line). Type `@` to name an agent: a list of them comes up, and Tab or Enter
puts one in, so you can write `@hetzner run the tests`, `close @hetzner`, or
`what are @api and @docs doing?`.

Voice is a mode of the same conversation: the microphone beside Voice off in
the panel, or `Ctrl+Shift+Space` (`Cmd+Shift+Space`), turns it on, and then
you talk and it talks back. Turn it off and the conversation goes on typed.
Closing the panel ends a typed conversation; a spoken one goes on until you
turn voice off.

Before it approves or sends anything that deletes, overwrites, force-pushes
or publishes, and before it closes an agent, it reads it back and waits for a
yes.

It's a Gemini Live conversation, with your own key (get one at
aistudio.google.com/apikey), so what you say or type goes to Google. Typed,
it still answers in Gemini's voice model, whose words are shown rather than
played. Paste it in
Settings (`Ctrl+,`, `⌘,` on a Mac), which keeps it in
`~/.config/crew/gemini.env`, readable by you alone; or put it there yourself:

```sh
GEMINI_API_KEY=your-key
```

or set `GEMINI_API_KEY` in the environment Crew starts in.

Qt doesn't cancel echo, so on speakers Crew stops listening while the
Supervisor talks, or it would hear itself. With headphones, turn on
Headphones in the panel and you can talk over it to interrupt.

Settings also picks the voice (or Speaks as, in the panel) and the language
and accent it speaks and listens for. That's the computer's first language
until you choose another: English (United Kingdom), say, or Dansk. In a
conversation, a new voice or language takes at once and says hello. The
iPhone app has the same choices in its voice settings. Picking a voice in
Settings plays a short sample of it.

`CREW_VOICE_INPUT=/path/to/file.wav` plays a recording in place of the
microphone, and `QT_LOGGING_RULES=crew.voice.debug=true` logs the
conversation and the tools it calls. `share/voice/SPEC.md` is how it works,
shared with the iPhone app.

## How it's put together

- `src/`: the window, in C++ and Qt Quick (QML).
- `crewd/`: `crewd`, in plain C++ with POSIX and libvterm and nothing else,
  so it builds as one small static binary. `crewd/protocol.h` is all the
  window shares with it; the two talk in length-prefixed CBOR.
  `crewd/install.sh` installs it on another computer.
- `3rdparty/libvterm/`: libvterm 0.3.3, as released.
- `bin/build`, `bin/test`: build, and run the tests (`QT_QPA_PLATFORM=offscreen`).
  `bin/build-crewd`: the ready-built `crewd`s in `dist/`.
- `tests/`: one Qt Test suite. It runs `crewd` in the same process, and
  stands in for ssh and the agents (`CREW_SSH`, `CREW_PROGRAM_CLAUDE`, …).

## What it doesn't do yet

- Antigravity agents start a new conversation when Crew restarts them;
  there's no way to give `agy` a conversation id up front.
- libvterm has no faint (SGR 2) text, so text an agent dims shows at full
  strength.
