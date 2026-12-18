package me.labagama.veto.command;

import me.labagama.veto.config.Messages;
import me.labagama.veto.config.PunishmentId;
import me.labagama.veto.service.PunishmentListener;
import me.labagama.veto.storage.SQLiteRepository.HistoryPage;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import me.labagama.veto.storage.SQLiteRepository.Type;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

final class HistoryView {
    private final Messages messages;

    HistoryView(Messages messages) {
        this.messages = messages;
    }

    void show(CommandSender sender, String target, int page, HistoryPage results, long now) {
        if (results.entries().isEmpty()) {
            sender.sendMessage(messages.render(page == 1 ? "history.empty" : "history.invalid-page",
                    Map.of("player", target, "page", Integer.toString(page))));
            if (page > 1) {
                sender.sendMessage(link(sender, "history.first", target, 1));
            }
            return;
        }
        sender.sendMessage(messages.render("history.title",
                Map.of("player", target, "page", Integer.toString(page))));
        for (Punishment entry : results.entries()) {
            var details = entry.details();
            var line = messages.render("history.entry", Map.of("id", PunishmentId.format(entry.id())), TagResolver.resolver(
                    Placeholder.component("type", Component.text(label(entry), messages.punishmentColor(action(entry)))),
                    Placeholder.component("status", status(entry, now))));
            var hover = messages.render("hover.history-entry", Map.of(
                    "actor", results.actorName(details.actor()), "created", historyTime(details.createdAt(), now),
                    "reason", details.reason()));
            if (details.expiresAt() != null) {
                hover = hover.append(Component.newline()).append(messages.render("hover.history-expiry",
                        Map.of("expires", historyTime(details.expiresAt(), now))));
            }
            if (entry.revokedAt() != null) {
                hover = hover.append(Component.newline()).append(messages.render("hover.history-revocation",
                        Map.of("revoked", historyTime(entry.revokedAt(), now),
                                "actor", results.actorName(entry.revokedBy()))));
            }
            if (entry.acknowledgedAt() != null) {
                hover = hover.append(Component.newline()).append(messages.render("hover.history-acknowledgment",
                        Map.of("acknowledged", historyTime(entry.acknowledgedAt(), now))));
            }
            sender.sendMessage(sender instanceof Player ? line.hoverEvent(hover)
                    : line.append(Component.newline()).append(hover));
        }
        if (page > 1 || results.hasNext()) {
            var links = Component.text();
            if (page > 1) {
                links.append(link(sender, "history.previous", target, page - 1));
            }
            if (page > 1 && results.hasNext()) {
                links.append(Component.space());
            }
            if (results.hasNext()) {
                links.append(link(sender, "history.next", target, page + 1));
            }
            sender.sendMessage(links.build());
        }
    }

    void showWarnings(CommandSender sender, String target, List<Punishment> warnings) {
        if (warnings.isEmpty()) {
            sender.sendMessage(messages.render("notices.warning-list-empty", Map.of("player", target)));
            return;
        }
        long now = System.currentTimeMillis();
        for (Punishment warning : warnings) {
            var details = warning.details();
            sender.sendMessage(messages.render("notices.warning-entry", Map.of(
                    "id", PunishmentId.format(warning.id()), "actor", details.actor(),
                    "created", Instant.ofEpochMilli(details.createdAt()).toString(), "reason", details.reason()),
                    TagResolver.resolver(
                    Placeholder.component("type", Component.text(label(warning), messages.punishmentColor(action(warning)))),
                    Placeholder.component("status", status(warning, now)))));
        }
    }

    private Component link(CommandSender sender, String key, String target, int page) {
        String command = "/veto:history " + target + " " + page;
        Component label = messages.render(key, Map.of("page", Integer.toString(page)));
        return sender instanceof Player ? label.clickEvent(ClickEvent.runCommand(command))
                : label.append(Component.space()).append(Component.text(command));
    }

    static String label(Punishment entry) {
        return switch (entry.details().type()) {
            case BAN -> entry.details().expiresAt() == null ? "Ban" : "Temporary ban";
            case IP_BAN -> "IP ban";
            case MUTE -> entry.details().expiresAt() == null ? "Mute" : "Temporary mute";
            case WARNING -> entry.details().expiresAt() == null ? "Warning" : "Temporary warning";
            case KICK -> "Kick";
        };
    }

    private static String action(Punishment entry) {
        var details = entry.details();
        return switch (details.type()) {
            case BAN -> details.expiresAt() == null ? "ban" : "tempban";
            case IP_BAN -> "ipban";
            case MUTE -> details.expiresAt() == null ? "mute" : "tempmute";
            case WARNING -> details.expiresAt() == null ? "warn" : "tempwarn";
            case KICK -> "kick";
        };
    }

    Component status(Punishment entry, long now) {
        if (entry.revokedAt() != null) {
            String action = switch (entry.details().type()) {
                case BAN, IP_BAN -> "unban";
                case MUTE -> "unmute";
                case WARNING -> "unwarn";
                case KICK -> null;
            };
            return Component.text(entry.details().type() == Type.WARNING ? "Lifted" : "Revoked",
                    action == null ? null : messages.punishmentColor(action));
        }
        return switch (entry.details().type()) {
            case WARNING -> warningStatus(entry, now);
            case KICK -> Component.text("Recorded");
            case BAN, IP_BAN, MUTE -> Component.text(
                    entry.details().expiresAt() != null && entry.details().expiresAt() <= now ? "Expired" : "Active");
        };
    }

    private Component warningStatus(Punishment entry, long now) {
        var details = entry.details();
        Long expiry = details.expiresAt();
        if (expiry != null && expiry <= now) return Component.text("Expired");
        var status = messages.render(entry.acknowledgedAt() == null
                ? "history.status-pending" : "history.status-acknowledged", Map.of());
        return expiry == null ? status : status.append(messages.render("notices.temporary", Map.of(
                "duration", PunishmentListener.formatTime(expiry - details.createdAt()),
                "remaining", PunishmentListener.formatTime(expiry - now))));
    }

    private static String historyTime(long millis, long now) {
        Instant timestamp = Instant.ofEpochMilli(millis);
        Duration distance = Duration.between(Instant.ofEpochMilli(now), timestamp).abs();
        return relativeTime(timestamp, distance, millis > now) + " (" + millis + ")";
    }

    private static String relativeTime(Instant timestamp, Duration distance, boolean future) {
        if (distance.compareTo(Duration.ofDays(7)) > 0) {
            return timestamp.atOffset(ZoneOffset.UTC).toLocalDate().toString();
        }
        if (distance.toMinutes() == 0) {
            return "now";
        }
        if (distance.toHours() == 0) {
            return relativeUnits(distance.toMinutes(), "minute", future);
        }
        if (distance.toDays() == 0) {
            return relativeUnits(distance.toHours(), "hour", future);
        }
        if (!future && distance.toDays() == 1) {
            return "Yesterday";
        }
        return relativeUnits(distance.toDays(), "day", future);
    }

    private static String relativeUnits(long count, String unit, boolean future) {
        String amount = count + " " + unit + (count == 1 ? "" : "s");
        return future ? "in " + amount : amount + " ago";
    }
}
