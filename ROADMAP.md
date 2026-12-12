# Roadmap

Where Crew is going, roughly in order. Nothing here is promised.

## 1. iPhone app

Watch your agents and answer them from your phone. It's on the
[`ios`](https://github.com/mhudack/crew/tree/ios) branch: design in
[`docs/ios.md`](https://github.com/mhudack/crew/blob/ios/docs/ios.md), protocol in
[`docs/protocol.md`](https://github.com/mhudack/crew/blob/ios/docs/protocol.md).

- [x] CrewKit: the protocol in Swift, tested against a real crewd and sshd
- [x] First version of the app: agents, the terminal, quick keys, the
      message box, new agent, computers and the phone's key
- [x] Builds in Xcode; on TestFlight (as Crew Harness) from GitHub Actions,
      on every push to `ios` that touches the app
- [x] App icon
- [ ] Peek: watch a terminal without resizing it
- [ ] Select and copy text from a terminal

Over ssh to start: the phone must reach the computer, directly or over
Tailscale.

## 2. Voice: a supervisor for all your agents

The goal: walk down the street with AirPods in and the phone in your
pocket, and work with every agent fluently. Hear when one needs you or has
finished, ask what any of them is doing, answer them, and give them new
work, without looking at a screen.

That has to live in Crew, not in the agents. Claude Code, Codex and agy
each have a voice mode, but each knows only itself, and hears and speaks
only on the computer it runs on: none of them works for an agent on a
server, or from the phone. Crew sees every agent on every computer and
knows what each is doing, so the voice lives where you are (the phone, or
the window), and only text goes to crewd, over the protocol it already
speaks.

Steps, each useful on its own:

- [ ] **Choose the voice technology.** Recognition, the voice that speaks,
      and the model that understands what you mean, possibly one
      speech-to-speech model doing all three (Gemini Live and others),
      against separate parts (Gemini Transcribe and its TTS, the other
      leading ones, Apple's on-device speech). What decides it: how well
      it hears code, paths and names on a street with AirPods; latency
      for a real conversation; tool calling; long sessions in the
      background on iOS; cost per hour; and where the audio goes.
- [ ] **Read the prompts off the screen.** The agents' status reports say
      that one is waiting, and what it asks, but not the numbered choices
      of a permission prompt or a question. crewd reads them off the
      screen, so they can be said aloud and answered by voice, as buttons
      on the phone, and on its notifications.
- [ ] **Dictation into one agent.** Push to talk on the phone, or hold a
      key in the window; the transcript goes in as a message, editable
      before it's sent. The agent's own vocabulary (its folder's file
      names, commands, branches) goes to the recognizer, so code and
      paths come out right.
- [ ] **Announcements.** Crew says when an agent needs you or is done:
      "api-server wants to run rm -rf build", "auneme fixed the login
      bug". Queued, never over you, with "needs you" first; summaries
      short enough to listen to, never the terminal read aloud.
- [ ] **The supervisor.** One conversation across all your agents, run by
      a model with Crew's tools: list the agents and what they're doing,
      read one, say something to one, answer one's question, switch to
      one. "What's crew up to?", "tell api-server to run the tests",
      "approve it", "go to dotfiles". It keeps track of who you're
      talking to, and the window or the phone follows along.
- [ ] **Out and about.** Hands-free on AirPods with the phone locked:
      background audio on iOS, AirPods' controls to talk and to stop,
      and picking up where it left off when the connection drops.

Two rules from the start:

- **Read back before anything destructive.** Speech gets misheard, so
  approving a command that deletes, pushes or spends is read back and
  confirmed first: "Approving rm -rf build on api-server: confirm?" Agents
  that skip permissions get the same care for what they're told to do.
- **Opt in, with your own key.** Audio goes to whichever service hears
  it, so voice is off until you turn it on, and the key is yours (or the
  hub's, with 3).

The agents' own voice modes still work at your desk, for an agent on the
computer you're at; Crew doesn't get in their way.

## 3. Sync across devices

The same computers, agents and state on every window and phone, without
setting each one up by hand. This needs a small service, the hub, and is
likely the paid part of Crew; everything else stays free and MIT.

- Sign in once; your computers and their order follow you
- A relay, so a phone reaches a computer that isn't on the internet,
  without Tailscale (bad for battery), end-to-end encrypted between device
  and crewd
- Push notifications, from the agents' status signals
- Later, for teams: watch each other's agents, with roles (owner,
  collaborator, viewer), and identity from Tailscale or the hub's sign-in
