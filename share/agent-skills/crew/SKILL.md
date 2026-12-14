---
name: crew
description: Inspect and edit Crew configuration (desktop and iOS) via flat JSON dotfiles or the crewd --config CLI. Use whenever the user asks to view or change Crew settings such as terminal font size, supervisor voice, spoken language, or barge-in on desktop or iOS.
---

# Crew Configuration

Crew stores its non-secret settings in flat JSON files and syncs both desktop and iOS configuration through the Crew Sync Hub so changes made by any agent take effect live on every device.

## Preferred Method: `crewd --config` CLI (works on local & remote machines)

Every agent running inside Crew has `CREW_CONFIG_DIR` and `CREW_CONFIG` set in its environment (`crewd --config` is also on `PATH`). Using the CLI works everywhere — locally on desktop/macOS and on headless remote servers (where `crewd` relays the change through any connected Crew desktop or iOS client, which saves the flat file and syncs with the Hub):

```sh
# Show all desktop + iOS config
crewd --config get

# Show one platform's config ("desktop" or "ios") or a single dotted key
crewd --config get ios
crewd --config get ios display.fontSize
crewd --config get desktop voice.voice

# Update a setting (validated, live-reloaded, and synced via Hub)
crewd --config set ios display.fontSize 16
crewd --config set ios voice.voice Kore
crewd --config set ios voice.language da-DK
crewd --config set desktop display.fontSize 15
crewd --config set desktop display.tabs horizontal
crewd --config set desktop voice.bargeIn true

# Show flat-file paths or the full schema with valid values
crewd --config path
crewd --config schema
```

## Direct Flat-File Editing (Desktop / Omarchy Dotfiles)

On desktop (Linux/Omarchy/macOS), Crew reads and live-watches flat JSON files in `~/.config/crew/` (or `$CREW_CONFIG_DIR`):

- `~/.config/crew/config.json` — desktop settings (live-reloaded immediately and synced to the Hub)
- `~/.config/crew/ios.json` — iOS settings (synced bidirectionally with the Hub and live-applied on iPhone)

Editing either JSON file directly works whenever Crew desktop is running (or on next launch). On headless remote servers without Crew desktop, use `crewd --config` instead so the edit relays to a connected Crew client and the Hub.

## Schema & Valid Values

| Target | Key | Type | Valid Values / Default |
| --- | --- | --- | --- |
| `desktop` | `display.fontSize` | integer | `9`–`32` (default `14`) |
| `desktop` | `display.scrollSpeed` | number | `0.25`–`5.0` (default `1.0`) |
| `desktop` | `display.tabs` | string | `vertical` or `horizontal` (default `vertical`) |
| `desktop` | `voice.voice` | string | `Puck`, `Charon`, `Kore`, `Fenrir`, `Aoede`, `Leda`, `Orus`, `Zephyr` (default `Puck`) |
| `desktop` | `voice.language` | string | `""` (automatic) or BCP-47 like `en-US`, `da-DK` |
| `desktop` | `voice.bargeIn` | boolean | `true` or `false` (default `false`) |
| `ios` | `display.fontSize` | integer | `8`–`22` (default `13`) |
| `ios` | `voice.voice` | string | `Puck`, `Charon`, `Kore`, `Fenrir`, `Aoede`, `Leda`, `Orus`, `Zephyr` (default `Puck`) |
| `ios` | `voice.language` | string | `""` (automatic) or BCP-47 like `en-US`, `da-DK` |

Secrets (`gemini.env`, `sync.json`, `id`) are intentionally stored separately and are never part of synced config files.
