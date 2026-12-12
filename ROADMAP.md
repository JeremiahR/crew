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

- [x] **Choose the voice technology.** One speech-to-speech model as the
      supervisor: Gemini 4 Live, given a vocabulary of your agents' and
      computers' names. On a test recording made outdoors on AirPods it got
      30 of 32 names and terms right; without the vocabulary, about half.
      Results and the test in [`research/voice`](https://github.com/mhudack/crew/tree/voice/research/voice),
      the design both apps follow in
      [`share/voice/SPEC.md`](https://github.com/mhudack/crew/blob/voice/share/voice/SPEC.md).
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
  it, so voice is off until you turn it on, and the key is yours, or
  comes from a Crew subscription (4).

The agents' own voice modes still work at your desk, for an agent on the
computer you're at; Crew doesn't get in their way.

## 3. Sync across devices

The same computers, agents and state on every window and phone, without
setting each one up by hand. This needs a small service, the hub. Run it
yourself, or use ours with a subscription (4); it's the same software
either way.

- Sign in once; your computers and their order follow you
- A relay, so a phone reaches a computer that isn't on the internet,
  without Tailscale (bad for battery), end-to-end encrypted between device
  and crewd
- Push notifications, from the agents' status signals
- Later, for teams: watch each other's agents, with roles (owner,
  collaborator, viewer), and identity from Tailscale or the hub's sign-in

## 4. Crew accounts: run it yourself, or subscribe

Everything works with your own setup: your own Gemini key, your own hub.
Or pay a few dollars a month and voice and sync just work, with nothing to
set up. Crew stays free and MIT; the subscription pays for the services
and the hosting.

- **Voice without a key.** A small Crew account service checks that you
  subscribe and gives your app a short-lived voice token (Gemini's
  ephemeral tokens: minutes long, voice only). The app still talks to
  Google directly, as with your own key. No key of Crew's is ever built
  into an app, where it could be pulled out.
- **Where credentials come from.** The window and the phone ask one place
  for voice credentials: your own key if you've set one, otherwise your
  Crew account. Nothing else in voice changes.
- **Usage that fits the price.** Hours of talking a day cost more than a
  few dollars, so the subscription includes an allowance of voice time,
  with a clear meter and a cap, not a surprise. Priced from real usage
  and Gemini Live's cost per hour.
- **Hosted hub.** The same hub as in 3, run by us. Sync is end-to-end
  encrypted, so the hub can't read your agents' screens, which can hold
  code and secrets, and ours is as safe to use as your own.
- **Paying.** On the web, with sign-in from the apps; in the iPhone app
  through Apple's in-app purchase (which takes 15–30%), or a link out
  where Apple allows it. Decide before pricing.
- **Accounts.** Sign in with Apple, Google or email; one account across
  your windows and phones; easy to cancel, and your data goes with you.
