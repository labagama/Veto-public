package me.labagama.veto.config;

import java.util.Locale;

public final class PunishmentId {
    private PunishmentId() {}

    public static String format(long id) {
        return String.format(Locale.ROOT, "#%04d", id);
    }
}
