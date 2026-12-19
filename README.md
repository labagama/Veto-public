# Veto

## Banning a player with custom reason
![Demo](demos/demo.gif)

**Moderation plugin for Paper 26.3, Java 25, SQLite.**

## Features

- Ban, tempban, IP ban, mute, tempmute, warn, tempwarn, unwarn, kick
- Paginated moderation history viewer with filters
- Punishment presets for fast repeatable actions
- Discord webhook and optional bot notifications
- Audit log entries with mode, ID, target, reason
- Database maintenance: stats, integrity check, wipe, forget, prune

## Custom presets and punishments section
![Demo](demos/demo2.gif)

## Requirements & Installation

- Paper server version 26.3
- Java 25 toolchain
- SQLite JDBC driver (bundled; no external database required)

## Commands & Permissions

| Command | Permission | Description |
|---|---|---|
| /ban <player> [duration] <reason> | veto.ban | Permanent ban |
| /tempban <player> <duration> <reason> | veto.tempban | Temporary ban |
| /ipban <player> [duration] <reason> | veto.ipban | IP ban |
| /unban <player|uuid> | veto.unban | Unban |
| /mute <player> [duration] <reason> | veto.mute | Permanent mute |
| /tempmute <player> <duration> <reason> | veto.tempmute | Temporary mute |
| /unmute <player> | veto.unmute | Unmute |
| /warn <player> <reason> | veto.warn | Issue warning |
| /tempwarn <player> <duration> <reason> | veto.tempwarn | Temporary warning |
| /unwarn <id> | veto.unwarn | Lift warning |
| /kick <player> <reason> | veto.kick | Kick player |
| /history <player> [page] | veto.history | View moderation history |
| /warnings [player] | veto.warnings | List warnings |
| /warnings.self | veto.warnings.self | View own warnings |
| /moderate <target> | veto.punish | Open moderation dialog for a player |
| /moderation <target> | veto.punish | Open moderation dialog for a player |
| /punish <target> | veto.punish | Open moderation dialog for a player |
| /preset list | veto.preset.list | List presets |
| /preset create <name> [type] [duration] [reason] [silent] | veto.preset.create | Create preset |
| /preset edit <name> [type] [duration] [reason] [silent] | veto.preset.edit | Edit preset |
| /preset delete <name> [confirm] | veto.preset.delete | Delete preset |
| /status | veto.status | Show webhook / bot status |
| /reload | veto.reload or veto.admin | Reload configuration & messages |
| /ui <token> <value> | (player only) | Send dialog submission value |
| /veto database stats | console-only | Show schema & counts |
| /veto database check | console-only | Run SQLite integrity check |
| /veto database wipe [confirm] | console-only | Preview removal of all known players |
| /veto database forget <uuid> [confirm] | console-only | Forget a player directory entry |
| /veto database prune <days> [confirm] | console-only | Prune players by last-seen age |

`/moderate`, `/moderation`, and `/punish` open the Paper native Dialog moderation menu for the named online player. The actor picks an action, optional preset, duration, reason, and silent/public mode; submission runs on the server thread. Requires `veto.punish`.

`veto.*` grants every permission listed above. Moderation commands default to `op`; `veto.warnings.self` defaults to `true`.

## Player punishment history and active warnings
![Demo](demos/demo3.gif)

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
