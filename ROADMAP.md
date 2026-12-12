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

## 2. Dictation and audio mode

Talk to your agents instead of typing, and hear them back: a full audio
mode, on the phone first, then in the window. Built provisionally on
Google's new Gemini speech models, for recognition and for the voice that
reads back; we'll compare them with on-device speech (Apple's, Whisper)
before settling.

- Dictation into any agent: push to talk, or hold a key in the window,
  and the transcript goes in as a message, editable before it's sent.
  Better than the iOS keyboard's dictation with code, paths and the
  agent's own vocabulary (file names, commands) in the prompt.
- Audio mode: hands-free, for walking, driving or AirPods. Crew reads out
  what an agent asks or has finished (from the agents' own status
  signals), and takes spoken
  answers: "yes", "the second one", "stop", or a whole new instruction.
- Summaries for the ear: what an agent did, short enough to listen to,
  rather than its terminal read aloud.
- Which agent you're talking to, always clear: by name, and switching by
  voice ("go to api-server").
- Privacy: audio leaves the device for Gemini, so it's opt-in, with an
  on-device fallback, and the API key is yours (or the hub's, with 3).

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
