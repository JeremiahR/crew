# Sync: the same agents on every window and phone

Status: plan, not built. Roadmap item 3 ("Sync across devices").

## The goal

Every Crew client (Mac, Linux windows, iPhone) shows the same computers and
agents, in the same order, and can open any of them. Close an agent on the
phone and it's gone from every window. Add a computer on one device and every
other device gets it automatically.

## Principles

1. **The hub stores only your versioned list of computers.** It never carries
   terminal traffic, never sees agent names, folders, or titles, and has no way
   to connect to any computer.
2. **Offload networking and machine auth to SSH and Tailscale.** Every
   connection is `ssh` to `crewd --stdio`, as today, over Tailscale or a public
   address. No relay, no hole-punching, no mDNS, no multi-address probing, and
   no custom host-key UI.
3. **Crew never touches `authorized_keys`.** Managing SSH access is outside
   Crew's scope. Desktops use your normal SSH setup; the iPhone shows a
   copyable command you run yourself (or use Tailscale SSH).
4. **Fewest moving parts.** One Cloudflare Worker and one D1 (SQLite) database.

## Why sync only computers, not agents

Each `crewd` already syncs its live list of agents — their order, names,
titles, `busy`, and `attention` — to every attached client. Putting agents in
the hub would create a second source of truth to reconcile and put terminal
metadata on a server.

The only thing clients don't share today is **which computers exist, their
order, and their SSH addresses**. Syncing that one versioned list is strictly
simpler. (Offline/sleeping computers keep showing their last-seen agents from
each client's local cache, as `seen` in `window.json` does today.)

```
 window (VM) ──┐                          ┌── sshd → crewd (VM)
 window (mini) ┤   ssh directly           ├── sshd → crewd (mini PC)
 Crew.app ─────┼── (Tailscale or   ───────┼── sshd → crewd (Mac)
 iPhone ───────┘    public address)       └── sshd → crewd (Hetzner)
        │
        └── HTTPS ── hub (Worker + D1): auth + versioned list of computers
```

## 1. The hub: auth and a versioned list

You run the hub on your own Cloudflare account (`wrangler deploy`): one Worker
and one D1 database with two tables (`accounts`, `tokens`).

### Auth

Use **Cloudflare Access** in front of `/auth/login` only, and Worker-issued
bearer tokens for API calls:

- `/auth/login` sits behind Cloudflare Access (Google, GitHub, email OTP, or
  OIDC — no passwords or IdP code of our own).
- The Worker verifies `Cf-Access-Jwt-Assertion` (checking its signature against
  Cloudflare Access's JWKS endpoint and the expected `aud` tag), mints a
  long-lived revocable bearer token (stored hashed in `tokens`), and hands it
  back to the app via a short-lived one-time code (`crew://` on iOS/macOS,
  loopback `http://127.0.0.1:<port>` on Linux).
- API routes (`/v1/*`) use a Cloudflare Access Bypass policy and authenticate
  with `Authorization: Bearer <token>` against D1. Native apps never juggle
  expiring Access cookies or 302 login redirects.
- For an initial personal v0 before wiring up the browser flow, a single bearer
  token generated once and pasted into Settings works against the exact same
  API.

### The directory

One row per account in `accounts`: `(email, version, directory_json)`.

`directory_json` is a simple ordered list of computers:

```json
{
  "computers": [
    { "id": "uuid", "name": "Mini PC", "address": "mike@mini.tail8ec48c.ts.net" },
    { "id": "uuid", "name": "Hetzner", "address": "dev@fulldna-devbox.tail8ec48c.ts.net" }
  ]
}
```

- `address` is `user@host` or `user@host:port`.
- Unknown fields are ignored on read, so older and newer clients stay
  compatible.
- Two routes:
  - `GET /v1/directory` → `{ version, computers }`
  - `PUT /v1/directory` with `{ version, computers }` → a single atomic
    `UPDATE accounts SET directory_json = ?, version = version + 1 WHERE email = ? AND version = ?`.
    If 0 rows match, return `409 Conflict`; the client re-reads and retries.
- **Polling:** clients fetch the directory and config on startup, on returning
  to the foreground, and every few minutes. No WebSockets, no Durable Objects.
- **Synced config (`GET`/`PUT /v1/config`):** desktop (`config.json`) and iOS
  (`ios.json`) flat configuration files (terminal font size, supervisor voice,
  spoken language, barge-in) are versioned in `accounts.config_version` /
  `accounts.config_json` with the same optimistic concurrency (`409 Conflict`).
  Desktop mirrors both in `~/.config/crew/config.json` and
  `~/.config/crew/ios.json` with live file watching; iOS stores flat files in
  Application Support. Managed agents on local or remote servers can read/edit
  either target via `crewd --config` (relayed through any connected Crew client)
  or the Supervisor's `config` tool.
- **Not synced:** secrets (`gemini.env`, bearer tokens, SSH keys, machine `id`),
  last-seen agents cache, currently selected agent, last agent kind. They stay
  local on each device.

### What the hub can and can't do

| | The hub |
| --- | --- |
| Carry, read, or store terminal traffic | **Never.** Not in the path. |
| Read agent names, folders, or titles | **Never.** Only `crewd` has them. |
| Connect to a computer or edit keys | **No.** Holds no SSH key and has no network route. |
| See the directory | **Yes.** Computer names and SSH addresses (`user@host[:port]`). |
| Go down | Each client keeps its last cached directory and stays connected; only directory edits stop syncing. |

## 2. Networking and SSH

Offload everything possible to `ssh` and Tailscale:

- **One address per computer.** Use each machine's Tailscale MagicDNS name
  (`mike@mini.tail8ec48c.ts.net`) or a public address (`user@host[:port]`).
  Tailscale already routes over a direct local path when two devices are on the
  same LAN or host (including macOS ↔ UTM VM) and over WireGuard when away.
  No `.local` mDNS, no multi-address probing, and no UTM networking changes.
  *(If multiple addresses are ever needed later for a non-Tailscale setup,
  race them in parallel with a short timeout rather than trying sequentially.)*
- **Host keys:**
  - **Desktop (Mac/Linux):** pass `-o StrictHostKeyChecking=accept-new` to
    `ssh`. OpenSSH automatically accepts and pins a new host's key into
    `~/.ssh/known_hosts` on first connect, and still refuses if a pinned key
    ever changes. No host-key UI in Crew.
  - **iPhone:** keeps its existing SwiftNIO SSH + `HostKeyPin` (already built;
    pins on first connect and rejects changed keys).
- **SSH keys (`authorized_keys`):** Out of scope for Crew — Crew never writes
  to `authorized_keys`.
  - Desktops use your normal SSH keys (kept unrestricted so remote `crewd`
    installs and upgrades keep working) or Tailscale SSH.
  - The iPhone keeps showing its Secure Enclave public key and a copyable
    one-liner when a computer rejects it. Default the one-liner to a restricted
    key with a `PATH`-safe forced command and proper permissions:

    ```sh
    mkdir -p ~/.ssh && chmod 700 ~/.ssh && sh -c 'p="\$HOME/.local/bin"; [ -x "$HOME/Applications/Crew.app/Contents/MacOS/crewd" ] && p="$p:\$HOME/Applications/Crew.app/Contents/MacOS"; for d in /Applications/Crew.app/Contents/MacOS /opt/homebrew/bin /usr/local/bin; do [ -x "$d/crewd" ] && p="$p:$d"; done; printf "restrict,command=\"sh -c \047PATH=%s:\$PATH exec crewd --stdio\047\" %s\n" "$p" "$1"' _ 'ecdsa-sha2-nistp256 AAAA… crew-iphone' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
    ```

    (With Tailscale SSH, `authorized_keys` isn't needed at all.)
- **macOS Remote Login:** Enable Remote Login (restricted to your user) and
  include `/Applications/Crew.app/Contents/MacOS` on `PATH` in the remote SSH
  command (or symlink `crewd` into `~/.local/bin`) so incoming SSH connections
  find `crewd`.

## 3. Computer identity and onboarding

**`local` goes away as a directory identity.** Each `crewd` generates a random
UUID once in `~/.config/crew/id` (machine-local; never sync in dotfiles) and
sends it in `welcome` (protocol v1 ignores unknown fields, so no version bump).

- A desktop window reads its local `crewd` id before connecting to directory
  entries, recognizes its own entry, and talks to it over the local Unix socket
  as before instead of SSHing to itself.
- **Migrating from `window.json`:** the first window to sign in offers to
  upload its existing computers. Because `window.json` holds local
  `~/.ssh/config` aliases (like `"hetzner"`), the window resolves each alias
  with `ssh -G <alias>` to get the real `user`, `hostname`, and `port`, grabs
  the remote `crewd` id from `welcome`, and skips local-only addresses (like
  `10.0.2.2`).
- **Adding a new desktop:** when a desktop signs in and its own `crewd` id
  isn't in the directory yet, Crew offers to add it, pre-filling its id,
  `$USER`, and its Tailscale MagicDNS name (from `tailscale status --json` if
  installed).

## Steps

### Step 1: hub and directory

- Cloudflare Worker + D1 (`accounts`, `tokens`): `/auth/login` behind Access,
  `GET`/`PUT /v1/directory` with bearer auth and optimistic `version` check.
- `crewd`: stable UUID in `~/.config/crew/id`, sent in `welcome`.
- Desktop (`src/`): sign in (or paste token), poll directory, resolve local id
  to Unix socket, add `-o StrictHostKeyChecking=accept-new` and macOS
  `Crew.app` `PATH` to `sshCommand`, migration + self-add prompts.
- iPhone (`ios/`): sign in (or paste token), poll directory, update
  `PhoneKey.installCommand` with `chmod` and `restrict,command=…`.

### Step 2: wake-up pushes (optional, opt-in per computer)

A push carries nothing from a terminal:

- When an agent transitions to `attention`, `crewd` asynchronously invokes
  `curl` (debounced, without blocking the event loop or colliding with agent
  PTY `SIGCHLD` reaping) to POST to the Worker with a per-computer push token.
- The Worker looks up the account's registered APNs device token(s) (stored in
  D1 only when pushes are enabled) and sends a **visible `alert` push with
  `mutable-content: 1`** (fallback body `"An agent needs you."`) containing
  only the opaque `computer_id` — *not* a silent `content-available: 1` push,
  which iOS throttles and drops.
- An iOS `UNNotificationServiceExtension` wakes, connects over SSH to that one
  computer within iOS's 30 s / 24 MB budget, and rewrites the notification body
  (`"website is waiting for you"`). If it can't connect in time, iOS shows the
  fallback.
- What the hub learns: when a computer wanted to wake the phone. Off unless
  enabled for that computer.

## Things to keep in mind along the way

- **Peek (watch without resizing):** roadmap item 1 should come early so
  checking an agent on the phone doesn't reflow it on the desktop.
- **iOS App Group + Keychain Access Group:** `PhoneKey` already uses
  `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` (so it works while locked),
  but doesn't yet set `kSecAttrAccessGroup`. Adding an App Group and Keychain
  Access Group early avoids migrating existing keys when Step 2 adds the
  `UNNotificationServiceExtension`.
- **Version skew:** clients and `crewd`s update at different times; ignore
  unknown fields in both the CBOR protocol and `directory_json`.
