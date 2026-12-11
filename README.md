![Crew with no agents yet](screenshot.png)

# Crew

Claude Code, Antigravity and Codex agents, each in its own terminal,
listed down the left of one window. It looks like Daybook and follows the Omarchy theme.

- **Every agent in the sidebar**: its name, its folder or the title the agent
  sets, and a dot for what it's doing. A pulsing accent dot means it's
  working; a solid accent dot means it finished while you were looking at
  another one; green means it's waiting; hollow means it hasn't started or
  has stopped.
- **Real terminals.** Each agent runs on its own pseudo-terminal, drawn by
  libvterm, with color, scrollback, mouse selection, and bracketed paste.
  Agents keep running while another one is shown.
- **Picks up where it left off.** Crew remembers its agents. A Claude Code
  agent gets its own conversation id when it is created and resumes that
  conversation the next time Crew starts it, even when several share a
  folder. Codex picks its own id once something has been said; Crew finds
  it in Codex's session files and resumes it with `codex resume` from then
  on. Restored agents start the first time you show them.
- **Skip permissions, per agent.** Turn on Skip permissions in the New
  agent dialog (or press `Ctrl+D` there) and the agent starts with
  `--dangerously-skip-permissions` (Codex:
  `--dangerously-bypass-approvals-and-sandbox`): it runs commands and
  changes files without asking. It stays that way when the agent restarts, and the agent
  is marked in red in the sidebar and the top bar.
- Agents run in your login shell, so they find the same `PATH` a terminal
  would (mise, Omarchy's agent accounts, and so on).

## Install

```sh
bin/build
cmake --install build --prefix ~/.local
```

Crew is then in the app launcher. It needs `libvterm`.

## Keyboard

Every key not listed here goes to the agent.

| Key | Does |
| --- | --- |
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
| `F1` | Every shortcut |
| `Ctrl+Q` | Quit |

Selecting with the mouse copies to the primary selection, and the middle
button pastes it. Hold Shift to select when the agent has the mouse.

## What it doesn't do yet

- Antigravity agents start a new conversation when Crew restarts them;
  there's no way to give `agy` a conversation id up front.
- libvterm has no faint (SGR 2) text, so text an agent dims shows at full
  strength.
