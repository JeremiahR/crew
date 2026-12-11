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
- [ ] Builds in Xcode; on TestFlight through Xcode Cloud
- [ ] App icon
- [ ] Peek: watch a terminal without resizing it
- [ ] Select and copy text from a terminal

Over ssh to start: the phone must reach the computer, directly or over
Tailscale.

## 2. Sync across devices

The same computers, agents and state on every window and phone, without
setting each one up by hand. This needs a small service, the hub, and is
likely the paid part of Crew; everything else stays free and MIT.

- Sign in once; your computers and their order follow you
- A relay, so a phone reaches a computer that isn't on the internet,
  without Tailscale (bad for battery), end-to-end encrypted between device
  and crewd
- Push notifications, from the signals in 3
- Later, for teams: watch each other's agents, with roles (owner,
  collaborator, viewer), and identity from Tailscale or the hub's sign-in

## 3. Knowing when an agent needs you

Today crewd guesses: an agent that goes quiet, or rings the bell, while
nobody looks gets `attention`. It can't tell a question from a finished
task from a crash. Better:

- **Ask the agents.** Claude Code has hooks (`Notification` when it wants
  permission or input, `Stop` when it's done); Codex runs a `notify`
  program. crewd sets these up so the agent tells it, instead of crewd
  guessing from output.
- **Read the screen** for what hooks don't cover: a permission prompt and
  its numbered choices, a `y/n` question.
- **Say which**, in the protocol: waiting for an answer (with the question
  and its choices), done, or failed. The window and the phone show each
  differently.
- **Answer from where you are:** the choices as buttons on the phone, and
  on its notification once there's push.
- Desktop notifications and a sound, optionally, when an agent you aren't
  looking at needs you.

## 4. Voice?

An open question: whether talking to agents beats typing to them.

- Dictation into the phone's message box works today, through the iOS
  keyboard.
- Push to talk, in the window and on the phone, sent as a message.
- Hearing what an agent asks (read aloud from 3's question), and answering
  "yes", "the second one", "stop" hands-free: walking, driving, AirPods.
- On the device where possible, so speech doesn't leave it.
