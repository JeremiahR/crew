# Understanding an agent

Click the amber waiting count in the desktop sidebar to see only agents
that need you. Click again to return to the normal list. On iPhone, open a
waiting agent and tap Review when available. Check the terminal for context
before selecting an option. Direct terminal input always remains available.

## What the daemon knows

Each terminal has its own observer, even with no clients attached. OSC 7501
reports supersede Claude hooks and Codex title signals. With parallel report
IDs, a blocked record outranks errors, working, done and idle. Several
simultaneously blocked records disable assisted answers. The output activity
heuristic can light a busy indicator but cannot create a pending question.

Claude's short-lived hook helper drains stdin, parsing at most 64 KiB.
It extracts the tool name and short description, first question or notification
message. It does not forward the full payload. These live fields and the
visible choices may contain private information. As with terminal text, the
existing opt-in Supervisor can receive them. The offline desktop host cache
omits observations and messages.

When the foreground reports a permission request or question, wait 150 ms
for rendering to settle, then inspect the last 32 visible rows without
scrollback. Recognize question lines ending in (y/n) or [y/n], and contiguous
numbered menus with a selected row, a question and an optional known footer.
A missing marker, truncated layout, sign-in, free-text prompt or unfamiliar
format needs manual review. A matching layout is evidence, not authentication.

The daemon binds the choice map to one opaque request and the rendered tail.
It checks again after draining PTY output. Changed content, another client's
input, a new report or a previous submission can invalidate the request.
The daemon writes only a recognized single key, with no automatic retry.
A response to a stale dialog cannot silently become approval of a new prompt.
The terminal may still change between a read and a write. Prefer native
request APIs where available.

## Debugging and replay

Run these on the agent host with a daemon built from this revision.

```sh
crewd --observe
crewd --capture-prompt SESSION_UUID
```

The first command prints a snapshot with session IDs, agent types, status
flags and up to 64 timestamped events per session. The second exports one
blocked layout with words replaced by placeholders except for known labels
and layout markers. It skips authentication prompts. Neither starts an
agent, attaches a viewer, records keystrokes or writes a file. Check exported
samples before sharing. Layout redaction is lossy, particularly for wrapping.

To reproduce a missed prompt, add the sample to [the corpus](../tests/observer-cases.json).
Set `labels` to the expected visible labels in order, and `yes` and `no` to the
expected single key when a mapping exists. Omit them for unsupported layouts.
Use synthetic text for any extra context. Run from the repository root.

```sh
cmake -S . -B build
cmake --build build --target crew_tests
QT_QPA_PLATFORM=offscreen build/crew_tests observerCorpus observerReplaysRenderedPrompts \
  observerFixtureRedactsContent observerRejectsCompetingQuestions observerMetadataRoundTrip \
  observerChecksChoicesAndConsumesOnce observerPTYRejectsOldReplies observerKeepsSiblingRequestsAndFiltersHookData
```

For a spoken or typed briefing, ask the Supervisor what needs attention and
what changed recently. It has access to recent state changes, broad tool
categories and terminal text. It cannot reconstruct an entire day or prove
a deployment succeeded from a process going idle. Crew saves up to 64 event records per agent in
`sessions.json` across daemon restarts. This history contains metadata,
not terminal transcripts or reusable approval tokens. Collecting these
events requires no model calls.

See [the protocol](protocol.md#session-observer) for request and history messages.
