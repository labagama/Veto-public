package me.labagama.veto.service;

import me.labagama.veto.config.PunishmentId;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import me.labagama.veto.storage.SQLiteRepository.Type;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;

import java.time.Instant;

final class DiscordPunishmentEmbed {
    private DiscordPunishmentEmbed() {}

    static MessageEmbed create(Punishment punishment, String actorName) {
        var details = punishment.details();
        boolean revoked = punishment.revokedAt() != null;
        String actor = revoked ? punishment.revokedBy() : details.actor();
        if (actorName != null && !actorName.isBlank()) {
            actor = actorName.replace("_", "\\_") + "\n(" + actor + ")";
        }
        boolean ipBan = details.type() == Type.IP_BAN;
        boolean temporary = details.expiresAt() != null;
        var timestamp = Instant.ofEpochMilli(revoked ? punishment.revokedAt() : details.createdAt());
        int color = switch (details.type()) {
            case BAN, IP_BAN -> 0xED4245;
            case MUTE -> 0x9B59B6;
            case WARNING -> 0xFEE75C;
            case KICK -> 0x95A5A6;
        };
        String type = switch (details.type()) {
            case BAN -> temporary ? "TEMPBAN" : "BAN";
            case MUTE -> temporary ? "TEMPMUTE" : "MUTE";
            case WARNING -> temporary ? "TEMPWARN" : "WARNING";
            default -> details.type().name();
        };
        String duration = temporary
                ? PunishmentListener.formatTime(details.expiresAt() - details.createdAt())
                : "Permanent";
        // IP-ban reasons can include the address even when the target is masked.
        String reason = ipBan ? "Available in Veto history" : fieldValue(details.reason());
        return new EmbedBuilder()
                .setTitle(!revoked ? "Punishment Applied" : details.type() == Type.WARNING
                        ? "Warning Lifted" : "Punishment Revoked")
                .setColor(color)
                .addField("ID", PunishmentId.format(punishment.id()), true)
                .addField("Type", type, true)
                .addField("Target", ipBan ? "an address" : fieldValue(details.targetName()), true)
                .addField("Actor", fieldValue(actor), true)
                .addField("Reason", reason, false)
                .addField("Duration", duration, true)
                .addField("Timestamp", "<t:" + timestamp.getEpochSecond() + ":F>", true)
                .setTimestamp(timestamp)
                .setFooter("Veto Moderation")
                .build();
    }

    private static String fieldValue(String value) {
        if (value == null || value.isBlank()) {
            return "—";
        }
        if (value.length() <= MessageEmbed.VALUE_MAX_LENGTH) {
            return value;
        }
        int end = MessageEmbed.VALUE_MAX_LENGTH - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }
}
