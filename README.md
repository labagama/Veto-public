# Veto

Veto is a moderation plugin for Paper servers. Staff can ban, mute and warn players from in-game menus or with commands, and Veto saves each of those actions in the player's history. It supports Paper 1.21.8 through 1.21.11, 26.1.2, 26.2, 26.3 and 26.4.1 with a single JAR.

[Download Veto on Hangar](https://hangar.papermc.io/labagama/Veto)

Watch a moderator mute a player for spamming:

https://github.com/user-attachments/assets/53bac379-f861-4a4d-a796-eb02b3831121

## What staff can do

- Open `/moderate` to pick an online player or look up someone who's played before.
- Choose when a ban, mute or warning expires, or leave it in place until you lift it.
- Kick an online player or ban an IP address.
- Save a preset for actions you use often, like a 10-minute mute for spam.
- Filter active punishments by type. Open a player's history to see who issued a punishment, why, and when it ended.
- Check which warnings a player has acknowledged. If they dismiss a warning, Veto shows it again on their next login unless it expires or staff lift it.
- Use silent mode to skip the public announcement. Staff with `veto.audit` still see the moderator's name, the reason and the punishment ID.

Browse saved presets and active punishments:

https://github.com/user-attachments/assets/ae949978-ae29-4867-bf5d-b6bbeb0090c2

Review a player's history and warnings:

https://github.com/user-attachments/assets/7dd40b5d-e71f-4d14-be19-9412788dac74

## Installing

Veto uses the same JAR on every Paper version it supports:

| Paper version | Java version |
|---|---|
| 1.21.8, 1.21.9, 1.21.10, 1.21.11 | 21 or newer |
| 26.1.2, 26.2, 26.3, 26.4.1 | 25 |

Paper still marks its 26.4.1 builds as beta and its 1.21.9 builds as alpha. Veto won't load on servers older than 1.21.8.

Players on older Minecraft versions can join through [ViaBackwards](https://hangar.papermc.io/ViaVersion/ViaBackwards) with ViaVersion installed.

1. Download the Veto JAR from Hangar.
2. Put the JAR in your server's `plugins` folder.
3. Restart the server. An operator can then run `/moderate` in game to open the menu.

You don't need to configure anything to get started. Veto stores records locally in SQLite.

Discord notifications are optional. To enable them, set up a webhook or bot in `plugins/Veto/config.yml` and run `/veto reload`. If you enable both, Veto uses the webhook.

## Commands and permissions

For commands marked `[-s]`, put `-s` before the target to skip the public announcement. You need `veto.silent` as well as the command's permission.

You need `veto.punish` to open the moderation menu. Each action in the menu also requires its own permission.

| Command | Permission | Description |
|---|---|---|
| `/ban [-s] <player> [reason]` | `veto.ban` | Permanently ban a player. |
| `/tempban [-s] <player> <duration> [reason]` | `veto.tempban` | Ban a player for the specified duration. |
| `/ipban [-s] <target> [reason]` | `veto.ipban` | Ban an online player's IP by name, or enter an IPv4 or IPv6 address directly. |
| `/unban [-s] <target>` | `veto.unban` | Lift a ban by player name or an IP ban by address. |
| `/mute <player> [reason]` | `veto.mute` | Mute a player until someone runs `/unmute` or lifts the mute in the menu. |
| `/tempmute <player> <duration> [reason]` | `veto.tempmute` | Mute a player for the specified duration. |
| `/unmute <player>` | `veto.unmute` | Lift a player's mute. |
| `/warn <player> <reason>` | `veto.warn` | Issue a warning. |
| `/tempwarn <player> <duration> <reason>` | `veto.tempwarn` | Issue a warning that expires. |
| `/unwarn <player> [id]` | `veto.unwarn` | Lift the newest active warning, or choose one by ID, such as `#0005` or `5`. |
| `/kick <player> [reason]` | `veto.kick` | Disconnect an online player. |
| `/punishments [filter] [page]` | `veto.punishments` | Browse active bans, IP bans, mutes and pending warnings. Filters are `all`, `bans`, `ipbans`, `mutes` and `warnings`. |
| `/history <player> [page]` | `veto.history` | View a player's moderation history. |
| `/warnings` | `veto.warnings.self` | View your active warnings in game, including those you've acknowledged. |
| `/warnings <player>` | `veto.warnings` | See a player's active warnings and whether they've acknowledged each one. |
| `/moderate [player]`, `/moderation [player]` | `veto.punish` | Open the moderation menu in game. Supply a player name to open their record. |
| `/punish <player>` | `veto.punish` | Open the moderation menu for the named player in game. Actions require their respective permissions. |
| `/preset` | Any preset management permission | Show preset command help. |
| `/preset list` | `veto.preset.list` | List saved punishment presets. |
| `/preset create <name> <action> <silent> [duration] <reason>` | `veto.preset.create` | Save a new punishment preset. |
| `/preset edit <name> <action> <silent> [duration] <reason>` | `veto.preset.edit` | Update an existing preset's settings. |
| `/preset delete <name> [confirm]` | `veto.preset.delete` | Preview a preset, then repeat with `confirm` within 30 seconds to delete it. |
| `/veto status` | `veto.status` | Show Discord webhook delivery and bot connection status. |
| `/veto reload` | `veto.reload` or `veto.admin` | Reload Veto's configuration and messages. |
| `/veto ui <token> [value]` | Player only | Respond to a text menu using the one-time token Veto provides. |
| `/veto database` | Local console only | Show database maintenance help. |
| `/veto database stats` | Local console only | Show the schema version and moderation counts. |
| `/veto database check` | Local console only | Run a SQLite integrity check. |
| `/veto database wipe` | Local console only | Preview removing every player from Veto's name directory. |
| `/veto database forget <uuid>` | Local console only | Preview removal of one player's directory entry. |
| `/veto database prune <days>` | Local console only | Preview removal of directory entries last seen more than the given number of days ago. |
| `/veto database <action> confirm <code>` | Local console only | Confirm a `wipe`, `forget` or `prune` within 30 seconds of the preview. |
| `/veto database <action> cancel` | Local console only | Cancel the pending cleanup for that action. |

Use durations like `30m` or `1d12h`. You can combine seconds (`s`), minutes (`m`), hours (`h`), days (`d`) and weeks (`w`). Use each unit only once.

For presets, `tempban`, `tempmute` and `tempwarn` require a duration. Leave it out for `ban`, `mute`, `warn` and `kick`. Set `<silent>` to `true` for a silent `ban` or `tempban` preset. Use `false` for all other presets.

If you ban an IP address directly, the ban appears in `/punishments ipbans` while active. It has no player history entry.

Directory cleanup keeps all punishments and their IDs. After cleanup, you may need to wait for a player to rejoin before you can look them up by name again.

### Additional permissions

| Additional permission | Default | Description |
|---|---|---|
| `veto.silent` | `op` | Use `-s`, create or use silent ban presets, and choose silent mode for custom menu actions. |
| `veto.audit` | `op` | Receive moderation audit notices, including silent actions. |
| `veto.admin` | `op` | Run `/veto reload`. Viewing `/veto status` requires `veto.status` separately. |
| `veto.preset.*` | `false` | Grant all four preset management permissions. |
| `veto.*` | `false` | Grant all Veto permissions, including preset management. |

Most command permissions default to `op`. Everyone gets `veto.warnings.self` by default. The separate `veto.reload` permission defaults to `false`, but operators can reload through `veto.admin`.

## Configuration

<details>
<summary>Default config.yml</summary>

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
