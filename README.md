# Veto

**Moderation plugin for Paper 26.3, Java 25, SQLite.**

## Features

- Ban, tempban, IP ban, mute, tempmute, warn, tempwarn, unwarn, kick
- Paginated moderation history viewer with filters
- Punishment presets for fast repeatable actions
- Discord webhook and optional bot notifications
- Audit log entries with mode, ID, target, reason
- Database maintenance: stats, integrity check, wipe, forget, prune

## Banning a player with a custom reason
![Demo](demos/demo.gif)

## Custom presets and punishments section
![Demo](demos/demo2.gif)

## Player punishment history and active warnings
![Demo](demos/demo3.gif)

## Requirements & Installation

- Paper server version 26.3
- Java 25 toolchain
- SQLite JDBC driver (bundled; no external database required)

## Commands & Permissions

| Command | Permission | Description |
|---|---|---|
| `/ban [-s] <player> [reason]` | `veto.ban` | Permanently ban a player. |
| `/tempban [-s] <player> <duration> [reason]` | `veto.tempban` | Ban a player for the specified duration. |
| `/ipban [-s] <target> [reason]` | `veto.ipban` | Ban an IP address by player name, IPv4 address, or IPv6 address. |
| `/unban [-s] <target>` | `veto.unban` | Lift a ban by player name or an IP ban by address. |
| `/mute <player> [reason]` | `veto.mute` | Mute a player until the mute is lifted. |
| `/tempmute <player> <duration> [reason]` | `veto.tempmute` | Mute a player for the specified duration. |
| `/unmute <player>` | `veto.unmute` | Lift a player's mute. |
| `/warn <player> <reason>` | `veto.warn` | Issue a warning. |
| `/tempwarn <player> <duration> <reason>` | `veto.tempwarn` | Issue a warning that expires. |
| `/unwarn <player> [id]` | `veto.unwarn` | Lift a warning. Supply a warning ID such as `#0005` to select a specific warning. |
| `/kick <player> [reason]` | `veto.kick` | Disconnect an online player. |
| `/punishments [filter] [page]` | `veto.punishments` | Browse active punishments. Filters are `all`, `bans`, `ipbans`, `mutes`, and `warnings`. |
| `/history <player> [page]` | `veto.history` | View a player's moderation history. |
| `/warnings` | `veto.warnings.self` | View your own active warnings in game. |
| `/warnings <player>` | `veto.warnings` | View the named player's active warnings. |
| `/moderate [player]`, `/moderation [player]` | `veto.punish` | Open the moderation menu in game. Supply a player name to open their record. |
| `/punish <player>` | `veto.punish` | Open the moderation menu for the named player in game. Actions require their respective permissions. |
| `/preset` | Any preset management permission | Show preset command help. |
| `/preset list` | `veto.preset.list` | List saved punishment presets. |
| `/preset create <name> <action> <silent> [duration] <reason>` | `veto.preset.create` | Save a new punishment preset. |
| `/preset edit <name> <action> <silent> [duration] <reason>` | `veto.preset.edit` | Update an existing preset's settings. |
| `/preset delete <name> [confirm]` | `veto.preset.delete` | Preview a preset, then repeat with `confirm` within 30 seconds to delete it. |
| `/veto status` | `veto.status` | Show Discord webhook delivery and bot connection status. |
| `/veto reload` | `veto.reload` or `veto.admin` | Reload Veto's configuration and messages. |
| `/veto ui <token> [value]` | Player only | Submit a response from the moderation interface. |
| `/veto database` | Local console only | Show database maintenance help. |
| `/veto database stats` | Local console only | Show the schema version and moderation counts. |
| `/veto database check` | Local console only | Run a SQLite integrity check. |
| `/veto database wipe` | Local console only | Preview removal of all known-player directory entries. |
| `/veto database forget <uuid>` | Local console only | Preview removal of one player's directory entry. |
| `/veto database prune <days>` | Local console only | Preview removal of directory entries last seen more than the given number of days ago. |
| `/veto database <action> confirm <code>` | Local console only | Apply a previewed `wipe`, `forget`, or `prune` using its confirmation code. |
| `/veto database <action> cancel` | Local console only | Cancel the pending cleanup for that action. |

Durations accept values such as `30m` or `1d12h`. Preset actions are `ban`, `tempban`, `mute`, `tempmute`, `warn`, `tempwarn`, and `kick`. Supply a duration only for the three temporary actions. Set `<silent>` to `true` for a silent ban or tempban preset, or `false` for a public preset.

| Additional permission | Default | Description |
|---|---|---|
| `veto.silent` | `op` | Use `-s` on supported commands or select silent mode for a supported preset or menu action. |
| `veto.audit` | `op` | Receive moderation audit notices, including silent actions. |
| `veto.preset.*` | `false` | Grant all four preset management permissions. |
| `veto.*` | `false` | Grant all Veto permissions, including preset management. |

Command permissions default to `op` except for `veto.warnings.self`, granted to all players by default, and `veto.reload`, which defaults to `false`. Operators can reload through `veto.admin`.

## Configuration

<details>
<summary>default config.yml</summary>

```yaml
# Veto moderation plugin configuration. Player-facing text lives in messages.yml.
# New keys from updates are added automatically; existing values are never overwritten.

mute:
  blocked-commands:
    - /msg
    - /me

login:
  timeout-seconds: 2

history:
  page-size: 10
  max-page-size: 100

webhook:
  enabled: false
  url: ''
  timeout-seconds: 5
  retry-delay-seconds: 1

bot:
  enabled: false
  token: ''
  startup-timeout-seconds: 30
  channel-id: ''
  guild-id: ''

force-text-mode: false
verified-player-heads: true
```

</details>
